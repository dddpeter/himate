# 工作总结报告：2026-12-06（HiMate · Personal Agent）

| 项 | 值 |
|---|---|
| 统计窗口 | 2026-12-06 00:00 ~ 23:59（CST） |
| 基线 | `976a962`（12-06 00:00 前最后一次提交） |
| 提交数 | **128**（含 1 笔 merge；119 条为 conventional commits 带 scope） |
| 代码量 | **254 文件 changed，+24965 / -1671**；新增 95 文件、删除 5 文件 |
| 版本跨度 | 0.2.5 → **0.2.29**，单日 21 次发版 |
| 当日评审 | `docs/reviews/2026-12-06-review.md`（覆盖前 66 提交） |
| 报告人 | Peter（李进德），改动由本人多台电脑上的 Agent 协作产出 |

---

## 一、一句话概览

昨日是**「长任务能力 + 会话稳定性」双主线攻坚日**：把 Agent 从「能对话」推到「能跑完长任务」——断点续跑、目标锚定、工具轮数预算、读取纪律、瞬态自动续跑成套落地；同时把流式会话的生命周期漏洞（幽灵流、锁滞留、停止失效、插话丢失）系统性收口。全天在多台电脑上迭代并发推进，版本号从 0.2.5 一路推到 0.2.29。

---

## 二、主线工作（按重要性）

### 主线 1：长任务体系——从「断就废」到「断了能接上」

| 提交 | 内容 |
|---|---|
| `0bb07e0` | **断点续跑**：中断回合存档 family，`resumeTurnId` 精确恢复原链路（新增 `AgentTurnStore` / `agent_turns` 表） |
| `7dd1f35` | 任务链**目标锚定**，目标升级为一等字段，续跑简报带目标 |
| `563f0cc` | 预算耗尽从硬错误转**分段续跑**（`BUDGET_EXHAUSTED` 结构化事件，插话随续跑保留） |
| `d6ab6b8` | 工具轮数预算**实质不设限**：默认 200/300，钳制 1-999，自动续跑分段上限 20 |
| `5a9ff5a` | 轮数预算配置化：chat 15 / research 25 取代硬编码 12 |
| `a31771d` | **读取纪律三件套**：重复读提醒 + 预算提示词 + 轮数水位顶栏 |
| `e66cdb4` | readFile 效率治理 + **瞬态故障自动续跑**（超时断连走 `UPSTREAM_TRANSIENT`，不再弹死错误卡） |
| `ffc4d57` | 前端续跑带目标简报：「继续当前任务：\<goal\>」替代裸「继续」 |
| `3ed3a52` | readFile 默认分段读取——治「整文件灌爆上下文」这个 doom loop 第一环 |
| `d72f74b` | readFile 效率翻倍：专用 10 万字符预算 + 默认 4000 行 |

配套文档：`docs/plans/2026-12-06-PLAN-LONG-TASK.md`、`2026-12-06-PLAN-TURN-RESUME.md`、`2026-12-06-PLAN-CONTEXT-ANCHOR.md`。

### 主线 2：流式会话生命周期收口（昨日事故最密集的地方）

停止按钮这一条线前后改了 **9 次**，是昨日真实战况：

- `520db31` 停止状态后端权威（`userStopped` 标记 + activeStreams 摘除 + join 拒绝）
- `78c761b` 停止连插话一起停 + 排队消息自动合并
- `ad7a15a` 停止后接着聊天**自动排队**（`SESSION_BUSY` 带 `blockedByStopped`）
- `924f614` 停止对媒体回合生效（立即放锁 + 结果弃用）
- `0915a61` 停止后锁归还加 15s 废弃宽限看门狗（余热幽灵流挂死不再永久占锁，二次事故）
- `17874db` SSE 超时不再放锁——收尾器拆 detach/release 两段
- `1caa751` 流生命周期一致性：join 有序接入、死 hub 拒绝、插话 TOCTOU 守卫 + 四处竞态
- `d50dddb` StreamHub 观看端重放窗口排队非文本事件（确认卡不再整场丢失）
- `011a107` SSE 超时幽灵流保活，观看窗口不再失明
- `e3530af` / `2be9387` / `7489f6c` 叫停记录持久化到 localStorage，堵住「刷新后自动接回余热旧流」与「历史叫停误杀排队消息」

插话链路基建：`fb731d0` 消费追踪 + 未送达事件、`2e355af` `interjection_undelivered` 补发（气泡标记未送达并转正式消息自动补发）。

### 主线 3：记忆压缩死循环（doom loop）治理

`2b115a9` 阈值挂钩模型窗口 + 摘要流式 + 防抖修正与指数退避；`4c1ae7a` 压缩保护当前轮 + 摘要注入进行中任务（第三根因）；`6ed4d48` hardTrim 归档移到 CAS 成功后（并发 add 不再重复归档）；`69c3814` 上下文防蒸发三件套（CJK 感知估算 + 占位降级 + 部分摘要）。
配套：`docs/plans/2026-12-06-compaction-doom-loop-fix.md`。

### 主线 4：工具能力与安全面

| 方向 | 提交 |
|---|---|
| 编辑 | `1892528` `edit_file_batch` 多处替换 + BOM/CRLF 鲁棒匹配 + 前端红绿 diff |
| LLM 出站 | `4129619` 工具调用出站守卫——LENGTH 判废整批 toolCall + 参数垫片 |
| 预览 | `0f4dd81` 通用文档预览（md/html/svg/docx/文本/图片，工具卡与附件行双入口） |
| 画图 | `e734395` 画图路由五重守门与反幻觉；`993a6ba` 结构图排除词表补技术图/示意图/svg |
| 读取 | `3961efb` readFile 起始行超长时截断并前进（`start_line` 不再原地打转） |
| 安全加固 | `39c2a9a` 确认面加固：`.env` 大小写变体、尾随空格绕过、grep 符号链接、拒绝留痕、sessionId 白名单 |
| Shell | `ba4c324` Windows 本地命令 shell 可选化（bash→PowerShell→cmd 优先级探测），**三层门与黑名单语义不变** |

### 主线 5：前端交互重构

- `8d8208c` **侧边文件预览 dock**（复刻 Octop ChatDockPanel：多 tab、路径去重、keep-alive、右缘拖宽、窄屏覆盖层降级、mode+宽度持久化、切会话清 tab）
- `c8c9666` **气泡时序化**：思考/工具/技能交替折叠组，替代类型分区堆叠
- `82f68dd` / `183b26f` 「积极工作感」：实时活动行、轨迹按轮分组、工具耗时、每轮小计、预算进度
- `92f719b` 思考过程直播与工具轨迹折叠概要；`d804132` 打开原生思考流（6 个模型档案构建点 `returnThinking(true)`）
- `2e355af` Mermaid 结构图块渲染（新增 `DiagramBlock`）
- 主题：`d56eaff` 亮色主题降刺眼提对比、`0b78980` 幽灵 CSS 变量与硬编码色全量清理、`cb43d49` 图标色随主题
- 排版：`c16c220` 气泡 markdown 配色增强（链接/标题/列表/引用/行内代码全走主题 token，六主题自适应）

### 主线 6：媒体与设置界面化（PLAN-MEDIA-UI R1–R4 一日走完）

`2a09f56` Provider 多实例改造 → `7b388bc` 设置→媒体 Tab → `7d2fff8` 其余 `.env` 项全面界面化 → `7ef4f26` 生图链路透出提示词润色与生成过程 → `ec8f655` 在线测试对误配 Chat 端点给出明确提示。

### 主线 7：桌面壳与运行时

`3147259` `--minimized` 静默启动驻留托盘；`d7792ea` 开机自启三平台服务与端点；`b520616` 服务监听可切仅本机/局域网（`LocalOnlyFilter` 动态化）；`345d125` 后端固定端口 18089 顺延探测（18089–18098）；`2a989fc` 升级装完仍显示旧前端（静态资源 no-cache + cache-buster）；`a8956c1` 自启 Run 键值引号被吞改 `\"` 转义穿透。

### 主线 8：技能、MCP 与并行会话

`6c381d2` 用户可选/指定技能强制注入 + 技能加载气泡；`e6d1514` **默认技能**（新会话未指定时自动套用，ADHD 模式常开）；`e8d8eba` 定时任务 / 斜杠命令 / HITL 策略接线（`CronManager`/`CronTools`/`CronDelivery`/`HitlPolicyService`/`SlashCommandCatalog` 全套落地，前端设置页与输入区改造）；`68a3627` CHAT 链路挂上 MCP 工具提供器；`af4e77d` **MCP 工具与内置同名时 MCP 优先**（`McpFirstToolProvider`，此前必然抛 `Duplicated definition for tool`）。

### 主线 9：工程门禁

`40a3218` 引入 **Checkstyle 门禁**并清零风格基线（`backend/checkstyle.xml`，validate 阶段自动执行，违规即构建失败）；`30e59dc` / `c42a2fb` 忽略 Agent 本地状态与部署产物。

---

## 三、按模块的代码分布

| 模块 | 文件数 | 新增 | 删除 | 说明 |
|---|---:|---:|---:|---|
| backend/main-java | 115 | 9785 | 723 | 30 个新类（cron/slash/llm/media/runtime 域） |
| frontend/components | 44 | 5341 | 545 | 24 个新组件（FileDock/DiagramBlock/AboutDialog 等） |
| backend/test | 45 | 4985 | 96 | 30 个新测试文件 |
| frontend/other-src | 8 | 1531 | 54 | stores / hooks / api / utils / types |
| frontend/build | 6 | 1457 | 165 | package.json、vite 配置（新增 mermaid 依赖） |
| docs | 21 | 1455 | 1 | 9 份计划 + 2 份评审 |
| backend/build | 2 | 164 | 1 | pom.xml + checkstyle.xml |
| desktop | 5 | 121 | 24 | tauri.conf.json、deploy-local.ps1 |
| backend/resources | 2 | 26 | 3 | application.yml、himate-version.properties |
| 根目录 | 6 | 100 | 59 | README / ARCHITECTURE / AGENTS / .gitignore |
| **合计** | **254** | **24965** | **1671** | |

**测试与主代码比例**：测试 4985 行 / 主代码 9785 行 ≈ **51%**，新增代码近一半是测试。

**变更热点**（触碰次数 Top 5）：`HiMateService.java`（29 次）、`tauri.conf.json`（24）、`deploy-local.ps1`（24）、`ARCHITECTURE.md`（24）、`frontend/types/index.ts`（20）。

---

## 四、新增能力 · 缺陷修复 · 工程债

**新增能力（27 项 feat 的主要项）**
断点续跑、目标锚定、分段续跑、工具轮数预算配置化、读取纪律三件套、瞬态故障自动续跑、`edit_file_batch`、通用文档预览、侧边文件预览 dock、气泡时序化、思考流直播、Mermaid 渲染、媒体多实例、设置界面化、定时任务、斜杠命令、HITL 策略、默认技能、开机自启、局域网监听、`--minimized`、Windows shell 可选化、MCP 优先、Checkstyle 门禁、国产模型思考流开关。

**缺陷修复（47 项 fix 的主要项）**
SSE 绝对超时掐断长流、超时后会话锁滞留、强制技能第 2+ 轮丢失、排队消息被历史叫停误杀、关键词子串误命中、SenseNova HttpClient 线程泄漏、SearXNG 缓存键不含地址、readFile 起始行超长原地打转、StreamHub 非文本事件丢失、并发归档重复、压缩供给器首回合挂空、媒体缺参静默禁用、Agent 参数越界生效、设置先改内存后落库、4 次首启崩溃。

**工程债（已知并记录在案）**
- MCP 工具绕过内置确认面（`68a3627` 引入的**产品设计缺口**，非昨日 bug）：MCP server 是用户显式配置的可信扩展点，补总闸需产品决策；建议至少在 README 声明「MCP 工具不经过内置确认面」。
- 会话键 map 长寿条目（`sessionLocks`/`imageSticky`）无清扫，残留竞态窗口。
- `req.id` 缺失时工具耗时徽章为空，需按名 FIFO 配对，收益不抵复杂度。
- 观感层：发版过密（单日 21 次），MSI 同版本 `REINSTALL` 静默空转风险需靠「弃用版本号」规避。

---

## 五、质量与验证证据

- 当日评审报告 `docs/reviews/2026-12-06-review.md`：5 路并行评审，覆盖前 66 提交，检出 **3 个 P1 / 4 个 P2 / 9 个 P3，全部修复**；另有 6 项核实后决定不修（附理由）。
- 评审基线：后端全量 **567 测全绿**、前端 `tsc -b && vite build` 绿。
- 修复后：`mvn test` → **571/571 通过**（+4 回归：跨线程技能注入 ×1、关键词边界 ×3）；`npm run build` 通过（1284 模块）。
- 字节级核实：对 langchain4j 1.18.0 与 Tomcat embed-core 10.1.34 反编译确认 `AbstractProcessor.timeoutAsync` 是**绝对时长**而非空闲计时——这正是 A1 的判据。

---

## 六、风险与教训

1. **首启崩溃连踩 4 次**：`2cac310`（LocalOnlyFilter 双构造器缺 `@Autowired`）、`42e647f`（FileTools 多构造器缺默认构造）、`8a1585b`（Spring 主类私有构造器，CGLIB 无法增强）、`ccf0588`（CronDelivery ↔ HiMateService 循环依赖，加 `@Lazy`）。**教训**：新增 `@Component`/`@Service` 的多构造器 Bean 必须显式 `@Autowired`，Spring 主类禁私有构造器，依赖成环用 `@Lazy` 而非硬解。
2. **发布节奏失控**：单日 21 次发版、版本号 0.2.5→0.2.29，其中 0.2.25/0.2.26 为规避 MSI 空转被主动弃用。**教训**：小步快提是对的，但发版号与版本号应解耦——弃用版本号是补丁式权宜之计。
3. **评审覆盖存在缺口**：当日 128 提交，评审只覆盖前 66 提交，**后 62 提交（14:53 → 23:41）无评审记录**，其中包含 Windows shell 可选化、MCP 优先、默认技能、cron/HITL 接线等高风险改动。
4. **安全敏感面确被触及**（按 AGENTS.md 要求单列）：`ShellTools` +107/-10、`ShellController` +54/-2、`LocalOnlyFilter` +20/-9、`ShellGuard` +1/-1，新增 `ShellControllerTest`（138 行）、`ShellToolsTest` +57、`LocalOnlyFilterTest` +22。shell 可选化提交的威胁模型声明明确：三层门不动、黑名单按命令文本匹配与 shell 种类无关。
5. **多机协作的隐性成本**：昨日合并提交 `df58492`（merge origin/main）存在，说明并发开发确实发生；分支 `feat-auth-password-token-lijinde-20261207` 与 main 同源，已 fetch 校验无遗漏。

---

## 七、未提交改动与今日进展

**工作区未提交（3 文件，+6 行）**：
- `backend/.../auth/JwtService.java`（+2）
- `backend/.../media/MediaEnvMigrator.java`（+2）
- `desktop/build-deb.sh`（+2）

**今日（12-07）已推进 21 个提交**，主线：
- `96998a5` fix(security) SVG 消毒补实体归一化与 set/xlink 封堵、重建测试去空转
- `5eca173` fix(media) MediaEnvMigrator 注入 env lookup，测试与本机环境变量解耦
- `6b42748` 易用性三连——cron 失败通知落会话、setup 非本机引导、预览错误人话化
- `6b8d6b4` 依赖健康可视——自检报告加修复指引、运行环境页新增健康卡片
- `e4142c5` 修正过期的产物名/测试数与两份计划文档状态行

---

## 八、下一步计划

| 优先级 | 事项 | 理由 |
|---|---|---|
| P0 | **补评审 12-06 后 62 提交**（14:53→23:41 区间，重点 shell 可选化 / MCP 优先 / cron-HITL 接线） | 昨日唯一未设防的高风险区 |
| P0 | 跑一次 push 前全量自检：`mvn test -DargLine=-Djava.io.tmpdir=...` + `npm run build` + Checkstyle | AGENTS.md 硬性要求，当前有 3 个文件未提交 |
| P1 | README 声明「MCP 工具不经过内置确认面」，或立项补 MCP 总闸/审批档 | 昨日记录在案的设计缺口 |
| P1 | 清理 `sessionLocks`/`imageSticky` 长寿条目清扫 | 残留竞态窗口 |
| P2 | 发版节奏与版本号解耦，去掉「弃用版本号」补丁 | 规避 MSI REINSTALL 空转的权宜之计 |
| P2 | 补齐 `req.id` 缺失时的工具耗时配对 | 观测面缺口，收益有限 |
| P2 | 处理 3 个未提交文件（JwtService / MediaEnvMigrator / build-deb.sh） | 跨机工作区遗留 |

---

### 附：数据来源

- 提交：`git log --all --since="2026-12-06 00:00" --until="2026-12-07 00:00"`（128 条，已 `git fetch --all --prune`）
- 代码量：`git diff --numstat 976a962 main`（254 文件）
- 交叉印证：`docs/reviews/2026-12-06-review.md`、`docs/reviews/2026-12-06-session-adversarial-review.md`
- 采集时间：2026-12-07 09:54 CST
