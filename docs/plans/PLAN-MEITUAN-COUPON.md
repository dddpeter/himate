# PLAN-MEITUAN-COUPON · 美团领券能力接入计划

> 版本：v1.5（2026-12-05） · 前置：PLAN-V3（技能系统已上线）
>
> **v1.4 决策反转：执行引擎去 Python 化，Java 原生 HTTP 直调美团接口（CouponApiClient + CouponAuthStore），技能目录已卸载。263 用例全绿。剩余：真实登录认证与首次领券联调（需用户在聊天里完成，token 绑设备）。**
>
> **v1.1 拍板（2026-12-04）：只做聊天触发领券（含首次认证引导），不做定时自动领券，不接飞书等任何外部推送。**
>
> **v1.2 增补：领券作为第一个「场景化功能」落地，前端新增场景框架（场景信封协议 + 场景中心抽屉 + 场景注册表），后续场景化功能按同一框架扩展（已拍板：右侧抽屉形态、沿用现有暗色令牌体系、不引组件库/路由）。**
>
> 目标：为 HiMate 增加**聊天触发领券**能力，复用已验证的 meituan-coupon 技能执行链（Hermes 侧生产运行半年，每日 06:00 班保持不变）。

## 0. 现状与复用判断

| 已有资产 | 状态 | 复用方式 |
|---|---|---|
| meituan-coupon 技能（`~/.agents/skills/meituan-coupon/`） | 生产可用（Hermes 机器），脚本自包含（python3 + requests）；**本机尚无此目录**，需按 §1 第 0 步迁移 | **执行引擎**：Java 侧 ProcessBuilder 调用，不重写协议 |
| 认证/token 文件（`~/.xiaomei-workspace/skills_local_cache/.shared/mt_auth_tokens.json`） | Hermes 机器已认证（永久 device_token 绑定）；**token 绑设备不可迁移**，本机首用走 M3 重新认证 | 各机各持本地原文件，不迁移不复制 |
| HiMate SkillRegistry | 已扫描 `~/.agents/skills` | 只读指令，**无脚本执行能力**——本计划补的就是执行层 |
| 意图路由 IntentClassifier | 规则 + LLM 兜底四条链 | 新增 COUPON 意图族 |

**明确不做**（v1.1 追加前两条；v1.4 反转第三条）：~~定时自动领券~~；~~飞书/OpenViking 等外部推送~~；~~Java 原生实现美团协议~~（v1.0 前提「认证链复杂」被证伪——读完全部脚本后确认协议为 5 个无签名 HTTPS POST + 本地 MD5，见 §9）；token 迁入 HiMate 托管上传（仍然只存本地文件，Rule #9 不变）。

## 1. 关键风险（先说最要命的）

**资产不在本机**（2026-12-04 实测）：技能脚本与 token 文件均只在 Hermes 机器；本机 `~/.xiaomei-workspace` 不存在、python3 无 requests。**第 0 步（M0）= 资产到位**：迁移技能脚本到 `~/.agents/skills/meituan-coupon/` + 安装 requests；token 因绑设备不可复制，本机首用必须经 M3 聊天登录流重新认证——M3 因此从「异常分支」升格为「首用必经路径」。

**每日一码**：美团服务端每账号每天只发一个 equityPkgRedeemCode。HiMate 取消定时任务后与 Hermes 06:00 cron **无执行位冲突**（Hermes 保持唯一自动执行位）：聊天触发若当日已由 Hermes 领过，只会拿到 `ALREADY_RECEIVED(4010)`，M2 的降级路径（自动查询并告知「今天已领取」）天然覆盖此场景，无需额外协调。

## 2. 里程碑

### M0 资产到位（前置）

- 从 Hermes 机器复制 `~/.agents/skills/meituan-coupon/` 整目录到本机同路径（脚本、references/ 话术文档一并带过来）
- 本机 python3 安装 requests（建议技能目录内附 requirements.txt 固化）
- token 不迁移；首用认证经 M3 完成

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

### M3 登录与认证聊天流（无 token 时的人工引导 · v1.1 升格为首用必经路径）

- 触发：`checkCouponAuth` 返回 no_token / invalid 且当前是聊天场景（HiMate 天然有人类交互，不走 Hermes 的「Cron 令牌恢复」路径）
- 流程：告知「手机号仅存本地」→ 用户提供 11 位手机号 → `auth.py send-sms` → 用户回复验证码 → `auth.py verify` → 成功提示可领券
- 红线：**登录只能用户主动发起**（Rule #12），HiMate 任何主动消息不得触发 send-sms；SMS 安全验证链接只取脚本输出的 `redirect_url`（Rule #13）
- 异常分支：terms 未同意 → 先走协议确认；`SMS_SECURITY_VERIFY_REQUIRED` → 引导浏览器打开 redirect_url

### M4 ~~每日自动领券~~（v1.1 已砍）

不做定时任务，不接任何推送渠道。领券只由用户聊天触发；结果即时在聊天内展示，执行记录照常落库供 M5 查询。Hermes 06:00 cron 保持唯一自动执行位，不动。

### M5 领券记录与前端展示

- 后端：`GET /api/v1/himate/coupon/records`（近 15 天）、`GET /api/v1/himate/coupon/status`（token/协议状态）；数据源 = query.py + SQLite 执行记录
- 前端：聊天内卡片（券名称/面额/有效期分行展示，对齐技能展示格式）
- v1.1：原「设置页领券开关 + 下次执行时间」随定时取消而移除；`coupon.enabled` 仅控制 CouponTools 是否注册
- 历史兜底展示沿用 token/phone 双维度查询语义

## 3. 配置项汇总（application.yml / .env）

```yaml
coupon:
  enabled: true             # 总开关（false 时 CouponTools 不注册）
  skill-dir: ~/.agents/skills/meituan-coupon   # 技能目录
  auth-file: ~/.xiaomei-workspace/skills_local_cache/.shared/mt_auth_tokens.json
  script-timeout-seconds: 30
```

## 4. 验收清单

| # | 场景 | 预期 |
|---|---|---|
| 1 | 聊天输入「帮我领美团券」（token 有效） | 实际执行 issue.py，按 is_first_issue 返回对应话术与券明细 |
| 2 | 同日再次领券（含 Hermes cron 已领场景） | ALREADY_RECEIVED → 查询并展示「今天已领取」的券，不冒充新领 |
| 3 | token 缺失/失效 | 引导登录流程，全程不自动发短信 |
| 4 | 本机挂代理环境 | 脚本调用正常（代理变量已剥） |
| 5 | 日志审计 | grep 不到任何完整 user_token |
| 6 | 「我领了什么券」 | 双维度查询返回历史记录，格式对齐技能话术 |

## 5. 工作量估算

| 里程碑 | 内容 | 估算 |
|---|---|---|
| M0 | 技能脚本迁移 + requests 安装（token 经 M3 重认证） | 0.5 天 |
| M1 | CouponScriptRunner + CouponResult + 环境隔离 | 0.5 天 |
| M2 | 意图路由 + CouponTools + 话术模板 | 1 天 |
| M3 | 登录聊天流（状态机 + 引导话术） | 0.5 天 |
| M5 | 查询接口 + 前端卡片 | 0.5 天 |
| 合计 | | **约 3 天**（含联调验收） |

## 6. 已拍板（2026-12-04）

1. ~~定时领券归属（方案 A/B）~~ → **砍掉定时领券**：Hermes 06:00 cron 保持唯一自动执行位，HiMate 只做聊天触发，冲突消解
2. ~~通知渠道（webhook/OpenViking/落库）~~ → **不接任何外部推送**：结果即时报表在聊天内 + 执行记录落库
3. 上线顺序：M0 → M1 → M2 → M3（本机无 token，实际首用即触发 M3）→ M5

唯一待办前置：meituan-coupon 技能脚本从 Hermes 机器迁移至本机（M0）。


## 7. 实施状态（v1.2 · 2026-12-04）

### 已实现（骨架，全部通过单测）

| 层 | 内容 |
|---|---|
| 后端 coupon 包 | `CouponProperties/CouponSettings`（yml 首跑默认 + SQLite app_config 真源 + volatile 运行时生效）、`CouponScriptRunner`（TZ 固定 + 剥 6 个代理变量 + 超时杀 + token 全链路脱敏）、`CouponResult`、`CouponAuthService`（登录状态机 UNAUTHENTICATED→SMS_SENT→VERIFY_REQUIRED→AUTHENTICATED）、`CouponTools`（claim/query/authCheck/startLogin/verifyLogin）、`CouponCopy`（话术常量）、`CouponRecordStore`（coupon_records 表） |
| 挂点 | Intent 新增 COUPON_CLAIM/COUPON_QUERY（规则词 + LLM 兜底，路由 chat 链路）；AssistantRegistry CHAT 家族挂 CouponTools（始终注册+调用时读总闸）；HiMateService.onToolExecuted 通用场景信封检测 → `SseEvent.scene`；DependencyHealthChecker 加 coupon 探针 |
| REST | `GET /coupon/status`、`GET /coupon/records?days=15`、`PUT /coupon/enabled` |
| 前端场景框架 | `scenes/registry.ts`（场景注册表）、`SceneCard.tsx`（消息内分发器 + 未知场景兜底）、`scenes.css`（票据卡/状态徽章/CTA 视觉规范，全走现有令牌）、`SceneCenterDrawer.tsx`（右侧抽屉，复用设置抽屉机制）、Sidebar「场景中心」入口 +「领美团券」快捷动作 |
| 美团券前端 | `CouponCard`（claimed/already/failed/auth_needed/sms_sent/verify_required/auth_ok/records 八种信封变体）、`CouponPanel`（总闸开关 + 认证态 + 今日状态 + 近 15 天记录 + 去聊天领券） |
| 测试 | `CouponScriptRunnerTest`（stub python 脚本验证代理剥离/TZ/解析/超时杀/token 脱敏）、`CouponAuthServiceTest`、`CouponRecordStoreTest`、`CouponToolsTest`（信封结构 + 主流程分支）；`mvn test` 228 全绿；`npm run build` 通过 |

### 场景信封协议（前后端契约，v1.2 核心设计）

工具返回 `{"copy":"话术","scene":{"type":"coupon.claimed","data":{...}}}`——LLM 只念 copy；
HiMateService.onToolExecuted 通用解析信封发 `scene` SSE 事件（经 StreamHub 广播，观看窗口同步）；
前端 `message.scene` 随消息持久化（服务端 blob 不校验形状，天然 round-trip）；
`scenes/registry.ts` 按 type 前缀分发渲染。**新场景扩展 = 后端一个信封工具 + 前端一个文件夹 + 一行注册。**

### 待 M0 后联调校准（代码内 TODO 标记）

- `TODO(SCRIPT)`：脚本 CLI 签名与输出字段名（code/is_first_issue/coupons/user_token/phone_masked/redirect_url 均为按 PLAN 假设）
- `TODO(COPY)`：话术逐条对齐技能 `references/response-copy.md`（当前按场景 A–E 语义占位）
- M0：迁移 `~/.agents/skills/meituan-coupon/` 到本机 + `pip install requests` + 首次聊天内登录认证


## 8. M0 校准记录（v1.3 · 2026-12-04，按真实脚本 v1.0.34）

### 真实契约 vs 骨架假设的差异（已全部校准）

| 契约点 | 真实脚本行为 | 骨架假设（已纠正） |
|---|---|---|
| 认证存储 | auth.py 经 skill_cache_cli.py 管理，嵌套 key `meituan-c-user-auth`，支持 legacy 迁移 | 直接读扁平 JSON（❌ 已改：身份一律从 token-verify 输出获取，不自己读文件） |
| 成败判定 | JSON `success` 字段是唯一依据；issue.py 业务错误分支（4010 等）exit 0 | exit code 判定（❌ 不可靠） |
| 错误码字段 | 业务错误在 `error`（ALREADY_RECEIVED…）；认证失效在 `reason`（no_token / token_expired_or_invalid） | 假设 `code` 字段 |
| token-verify | success=true 仅表示脚本执行成功，真实有效性看 `valid`；valid=true 时输出携带 user_token/phone_masked | 假设 valid 即 success |
| 券明细字段 | format_coupon：name / discount_amount / use_condition / valid_start / valid_end / jump_url | 假设 name/amount/expiry |
| query.py | 必须传 `--dates`（YYYYMMDD 或区间，含首尾）；输出 records[]（redeem_code + coupons[]），脚本内部已做 token→phone 维度兜底 | 假设无 dates 参数 |
| 协议流 | auth-flow 约定「用户输入手机号即视为同意」→ send-sms 前自动 terms-accept；terms-accept/decline 是独立子命令 | 假设 terms 只读 |
| 安全验证 | 20010 输出 `redirect_url` 字段；验证完成后**重发 send-sms**（无需重新输手机号） | 假设一次性 |
| Python 依赖 | 脚本实际用 **httpx**（SKILL.md 写 requests 不准确）；本机 httpx 0.28.1 已在位 | requests |

### token 安全的补强（Critical Rule #10 审计）

token-verify 输出中的 user_token 是运行时才可知的，`runScript` 的入参脱敏覆盖不到——`tokenVerify()`
对 raw 做**二次脱敏**（输出 token → «REDACTED»）；`CouponResult.toString()` 对 userToken 字段脱敏。
验收项「grep 不到完整 user_token」在日志/异常/记录三层均成立。

### 有意偏差（HiMate 侧，均已记录）

1. **跳过「领券后询问定时领券」**：SKILL.md 要求发券成功后 cron-status 提醒——v1.1 已拍板 HiMate 不做定时，跳过（Hermes 侧 cron 不受影响）。
2. **场景 D 兑换码单日归属**：query.py 输出 records[] 不含单日日期，话术的「（日期）领取」退化为查询范围表述；券明细完整展示。
3. **登录成功话术**：技能未定义（auth-flow 只说重新 token-verify），自拟「认证成功！现在可以直接说「帮我领美团券」了。」
4. **ShellTools 双通道**：技能装进 `~/.agents/skills/` 后 SKILL.md 会进聊天技能清单，模型理论上可经本地命令工具直调脚本绕过 CouponTools 的门禁/脱敏/落库——`agent.shell.allowed` 默认 false（工具不可见）即天然阻断；若未来开启本地命令，需在 ShellGuard 里把 meituan-coupon 脚本列入敏感命令确认。

### 剩余待办（用户侧）

- 聊天里对 HiMate 说「帮我领美团券」→ 走协议确认 + 手机号 + 验证码完成本机首次认证（token 绑设备，不可迁移）
- 首次真实领券联调：核对券明细展示 / 落库 / 场景卡渲染与官方话术一致性
- 场景中心打开总闸（`coupon.enabled` 默认 false）


## 9. v1.4 执行引擎去 Python 化（2026-12-04）

### 决策反转的理由

v1.0「明确不做 Java 原生实现」的前提是「认证链复杂且已有人类验证过的实现」——该判断基于
Hermes 侧转述，写于读到脚本之前。M0 逐行核对 auth.py/issue.py/query.py/common.py 后证实：

- 全部 5 个接口均为**普通 HTTPS POST + JSON**，无签名、无加密头；
- device_token 与领券码都是**本地 MD5**（`MessageDigest` 一行）；
- 本地历史存储为纯 JSON 文件（Windows 下连文件锁都没有）。

协议复杂度远低于预期，前提不成立，用户拍板（2026-12-04）改为 Java 原生。

### 新架构

| 组件 | 职责 | 替代 |
|---|---|---|
| `CouponApiClient` | 5 端点 HTTP 直调（JDK HttpClient 零新依赖）+ 响应映射（错误码表/format_coupon/redirectUrl 与脚本逐项对齐），产出同一 `CouponResult` | CouponScriptRunner（进程封装，已删） |
| `CouponAuthStore` | `~/.himate/coupon/auth.json`：user_token/device_token/phone_masked/terms_accepted，原子写，device_token 一次生成永不覆盖，logout 仅清 token（auth.py 同语义） | skill_cache_cli + xiaomei-workspace 共享文件 |
| `coupon_records.redeem_code` 列 | 当日码复用 + 查询接口入参 + 领取日期对应（比脚本 JSON 历史更规范，且**不绑 token**——重新登录后历史天然可查，phone 维度兜底不再需要） | mt_ods_coupon_history.json 双维度文件 |

上层（CouponTools 话术流/CouponAuthService 状态机/CouponController/前端卡片面板）零逻辑改动。

### 收益与代价

- 收益：部署不再依赖 python/httpx（单 jar 全搞定）；测试改本地 HttpServer mock（无子进程、无外呼、更快）；错误处理进 JVM；**技能目录卸载消除「模型看 SKILL.md 用 bash 直调脚本」双通道**（v1.3 偏差 #4 随之关闭）
- 代价：美团改协议需自行跟进（原本可蹭 Hermes 技能更新，但两者本就独立部署，实际收益有限）；「人类验证过的实现」保险失效，Java 版需自己的首次联调（token 绑设备，认证本来就要重做）

### 剩余待办（用户侧，不变）

- 聊天里对 HiMate 说「帮我领美团券」→ 协议确认 + 手机号 + 验证码完成本机首次认证
- 首次真实领券联调：核对券明细展示 / 落库 / 场景卡渲染与官方话术一致性
- 场景中心打开总闸（`coupon.enabled` 默认 false）
- 配置迁移提示：`coupon.skill-dir/auth-file/python` 三个旧配置键已废弃（app_config 存量键无害），新增 `coupon.sub-channel-code`（默认带技能 config.json 的渠道码值）


## 10. v1.5 场景中心规模化重设计（2026-12-05，前端）

用户要求场景中心美化并支持几十到几百个场景。前端改动（零后端/契约变化）：

- `SceneDef` 注册表扩展：`category`（分类筛选）+ `status`（异步徽章加载器，如美团券的
  「今日已领/待绑定/未开启」）；新增场景仍是一个文件夹 + 一行注册
- 场景中心改为**两级视图**：首页（搜索框 + 分类 chips + 自适应卡片网格，徽章并行加载）
  ↔ 详情（返回 + 场景头 + Panel）；规模承载经 121 个 mock 场景实测验证（搜索/过滤/详情全链路）
- CouponPanel 美化：hero 卡（名称 + 认证徽章 + 总闸开关）+ 统计磁贴（今日领券/记录数）
  + 瘦记录行（悬停高亮、限高滚动）
- 抽屉加宽至 min(560px, 94vw)，网格区独立滚动
