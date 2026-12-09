# PLAN-MEITUAN-COUPON · 美团领券能力接入计划

> 版本：v1.0（2026-12-04） · 前置：PLAN-V3（技能系统已上线）
>
> 目标：为 HiMate 增加**聊天触发领券**与**每日自动领券**两种能力，复用已验证的 meituan-coupon 技能执行链（Hermes 侧生产运行半年，每日 06:00 班）。

## 0. 现状与复用判断

| 已有资产 | 状态 | 复用方式 |
|---|---|---|
| meituan-coupon 技能（本机真身：`/media/mydata/linux_home/hermes/skills/meituan-coupon/`，2026-12-04 与官方包 meituan-coupon-skill-20261204.tar.gz 逐文件比对一致，v2.0.0） | 生产可用，脚本自包含（python3 + requests） | **执行引擎**：Java 侧 ProcessBuilder 调用，不重写协议 |
| 认证/token 文件（`~/.xiaomei-workspace/skills_local_cache/.shared/mt_auth_tokens.json`） | 本机已认证（永久 device_token 绑定） | **与 Hermes 共用同一份**，不迁移不复制（token 绑设备，跨文件复制不可靠） |
| HiMate SkillRegistry | 默认只扫 `~/.agents/skills` 与 `~/.himate/skills`，**meituan-coupon 不在扫描范围**（真身在 hermes/skills） | M1 配置 `skills.dirs` 追加 hermes/skills，或 symlink 到 `~/.himate/skills/`——二选一，M1 交付时定 |
| 意图路由 IntentClassifier | 规则 + LLM 兜底四条链 | 新增 COUPON 意图族 |

**明确不做**：Java 原生实现美团协议（认证链复杂且已有人类验证过的实现）；把 token 迁入 HiMate 存储（违反技能 Critical Rule #9「token 仅存本地原文件」）。

## 1. 关键风险（先说最要命的）

**每日一码冲突**：美团服务端每账号每天只发一个 equityPkgRedeemCode。当前 Hermes cron 每天 06:00 领券占用当日额度，HiMate 定时任务若同样 06:00 触发，后跑的一方只会拿到 `ALREADY_RECEIVED(4010)`。**协调策略（需拍板）**：

- 方案 A（推荐）：HiMate M4 上线验收通过后，Hermes 侧美团 cron 退役，定时领券整体迁入 HiMate（能力收敛到一个系统）
- 方案 B：错峰共存——HiMate 改到 06:30，先跑的一方领到即止（浪费一个执行位，且两份通知）

## 2. 里程碑

### M1 脚本执行层：CouponScriptRunner（后端基础设施）

新增 `coupon/CouponScriptRunner.java`，封装对技能脚本的调用，全部硬规则内建：

- 调用 `auth.py token-verify` / `issue.py --token <t> --phone-masked <p>` / `query.py` / `auth.py terms-check`
- 环境固定：`TZ=Asia/Shanghai`（Critical Rule #15 时区）；**剥离全部代理环境变量**（HTTP_PROXY/HTTPS_PROXY/ALL_PROXY 大小写共 6 个，美团国内 API 撞代理必报 Unknown scheme——2026-12-01 实测坑）
- 超时 30s + 超时杀进程；stdout 按行收集，JSON 结果统一解析
- **token 安全**：user_token 只从 token 文件读取传入子进程参数，**任何日志不得输出完整 token**（Critical Rule #10）；token 文件路径可配，默认沿用 `~/.xiaomei-workspace/skills_local_cache/.shared/mt_auth_tokens.json`
- 结果模型 `CouponResult`：success / is_first_issue / error_code / coupons[]（名称/面额/有效期）

### M2 聊天触发领券（核心交付）

- **意图路由**：`Intent` 枚举新增 `COUPON_CLAIM`（领券执行）/ `COUPON_QUERY`（查记录）；IntentClassifier 规则词命中（领券/优惠/红包/省钱/羊毛/有什么活动 + 美团/外卖/吃饭/点等品类词组合），LLM 兜底判断沿用现有 classify
- **CouponTools**（LangChain4j `@Tool`，注册进 chat assistant，落点同 `registerSkillTools`）：
  - `claimCoupon()`：token-verify → 有效则直接 issue.py → 按 `is_first_issue` 区分话术；`ALREADY_RECEIVED` 时自动调 query.py 查当天已领券并明确告知「今天已领取」（Critical Rule #6 唯一例外）
  - `queryCouponHistory(dateRange)`：query.py 双维度兜底（token 维度优先，空则 phone 维度）
  - `checkCouponAuth()`：token/协议状态检查，供登录引导判断
- **话术映射**：技能 `references/response-copy.md` 的场景 A/B/C/D/E 话术内置为 Java 常量模板（Critical Rule #1 话术即全部输出；禁止把内部执行过程讲给用户）
- **执行红线**：每次触发必须实际执行脚本（Rule #5，禁止凭记忆答「已领过」）；发券失败立即终止不查记录（Rule #6）；每天一码，issue.py 自动复用当日码（Rule #8）

### M3 登录与认证聊天流（无 token 时的人工引导）

- 触发：`checkCouponAuth` 返回 no_token / invalid 且当前是聊天场景（HiMate 天然有人类交互，不走 Hermes 的「Cron 令牌恢复」路径）
- 流程：告知「手机号仅存本地」→ 用户提供 11 位手机号 → `auth.py send-sms` → 用户回复验证码 → `auth.py verify` → 成功提示可领券
- 红线：**登录只能用户主动发起**（Rule #12），HiMate 任何主动消息不得触发 send-sms；SMS 安全验证链接只取脚本输出的 `redirect_url`（Rule #13）
- 异常分支：terms 未同意 → 先走协议确认；`SMS_SECURITY_VERIFY_REQUIRED` → 引导浏览器打开 redirect_url

### M4 每日自动领券（定时 + 通知）

- **CouponScheduler**：Spring `@Scheduled(cron = "${coupon.schedule:0 0 6 * * ?}", zone = "Asia/Shanghai")`，单线程调度器防重叠；`coupon.enabled` 总开关（默认 false，验收后才开）
- 执行链与 M2 相同（token-verify → issue），但**失败不发短信**（无交互场景，Critical Rule #16）
- **通知渠道**（需拍板，HiMate 当前无 IM 出口）：
  - 选项 1：飞书自定义机器人 webhook（最简，一条 markdown 消息，复用领券结果话术）
  - 选项 2：写入 OpenViking 备忘 + 前端通知中心（纯站内）
  - 选项 3：暂时只落库，前端 badge 展示
- 失败处理：ALREADY_RECEIVED 视为当日已完成（静默/简讯）；token 失效 → 通知「需要重新认证」并停止当天重试；连续 3 天失败 → 通知升级
- 执行记录落库（SQLite，复用 PLAN-V3 存储底座）：每次执行的日期/结果/券明细/耗时，供 M5 查询

### M5 领券记录与前端展示

- 后端：`GET /api/v1/himate/coupon/records`（近 15 天）、`GET /api/v1/himate/coupon/status`（token/协议/定时开关状态）；数据源 = query.py + SQLite 执行记录
- 前端：聊天内卡片（券名称/面额/有效期分行展示，对齐技能展示格式）；设置页加领券开关与下次执行时间
- 历史兜底展示沿用 token/phone 双维度查询语义

## 3. 配置项汇总（application.yml / .env）

```yaml
coupon:
  enabled: false            # 总开关（M4 验收后开）
  skill-dir: /media/mydata/linux_home/hermes/skills/meituan-coupon   # 技能目录（真身；SkillRegistry 需同步加扫描路径，见 §0）
  auth-file: ~/.xiaomei-workspace/skills_local_cache/.shared/mt_auth_tokens.json
  schedule: "0 0 6 * * ?"   # 每日自动领券（Asia/Shanghai）
  notify:
    channel: webhook        # webhook / openviking / none
    webhook-url: ""         # 飞书自定义机器人
  script-timeout-seconds: 30
```

## 4. 验收清单

| # | 场景 | 预期 |
|---|---|---|
| 1 | 聊天输入「帮我领美团券」（token 有效） | 实际执行 issue.py，按 is_first_issue 返回对应话术与券明细 |
| 2 | 同日再次领券 | ALREADY_RECEIVED → 查询并展示「今天已领取」的券，不冒充新领 |
| 3 | token 失效 | 引导登录流程，全程不自动发短信 |
| 4 | 本机挂代理环境 | 脚本调用正常（代理变量已剥） |
| 5 | 定时 06:00 自动执行 | 领券成功 + 通知渠道收到结果；失败有通知 |
| 6 | HiMate 与 Hermes cron 并存期间 | 每天只有一方实际领到，另一方收到 ALREADY_RECEIVED 且正确降级 |
| 7 | 日志审计 | grep 不到任何完整 user_token |
| 8 | 「我领了什么券」 | 双维度查询返回历史记录，格式对齐技能话术 |

## 5. 工作量估算

| 里程碑 | 内容 | 估算 |
|---|---|---|
| M1 | CouponScriptRunner + CouponResult + 环境隔离 | 0.5 天 |
| M2 | 意图路由 + CouponTools + 话术模板 | 1 天 |
| M3 | 登录聊天流（状态机 + 引导话术） | 0.5 天 |
| M4 | Scheduler + 通知渠道 + SQLite 记录 | 1 天（通知渠道选 webhook） |
| M5 | 查询接口 + 前端卡片与设置页 | 1 天 |
| 合计 | | **约 4 天**（含联调验收；通知渠道改 OpenViking/前端方案 +0.5 天） |

## 6. 待拍板项

1. 定时领券归属：方案 A（HiMate 接管，Hermes cron 退役）还是方案 B（错峰并存）？
2. 通知渠道：飞书 webhook / OpenViking 站内 / 仅落库？
3. M2 上线顺序：聊天触发先上（不与 Hermes cron 冲突，无风险），自动领券等拍板后再开——默认按此顺序执行
