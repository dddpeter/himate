# 2026-12-06 计划：跨重启断点续跑（AgentTurnStore 数据接通消费端）

- 状态：已实施（同日落地，后端全量 627 测试绿 + 前端 build 绿；桌面实机重启续跑验收待发版后补）
- 实施偏差记录：① 续跑入口未开独立端点，改走既有 `/chat/stream` 通道 + `ChatRequest.resumeTurnId` 字段（SSE/hub/排队重发全复用）；② 新增 `agent_turns.family` 列（照 task_goal 补列模式）——research 中断后续跑按原家族直派，这是「绕过意图分类」的另一半：分类器能绕，链路家族不能丢；③ 横幅按钮按 family 显示（老数据/媒体回合无 family → 只保留「重新发送」）

> 背景结论先行：同日完成的「LangChain4j → AgentScope Java」迁移评估（净省约 13% 代码、74% 厚层为产品资产省不掉）判定**不为省代码换底层**。本计划用几百行改动拿下迁移收益清单里最大的一条——跨重启续跑，进一步降低迁移必要性。评估摘要见文末附录。

## 一、动机

进程重启/崩溃后，被打断的回合目前只能「重新发送」原消息从零重跑。中断往往发生在多轮工具循环的第 N 轮，重跑意味着重复消耗 token 与时间。目标是把横幅升级为「从断点继续」：不重跑，让 agent 基于已有进度接着做。

## 二、现状资产盘点

已有（地基全部就位）：

| 资产 | 位置 | 作用 |
|---|---|---|
| 回合状态机 | `backend/.../db/AgentTurnStore.java` | RUNNING/AWAITING_APPROVAL → COMPLETED/FAILED/INTERRUPTED 单向终态；user_message、rounds 落盘 |
| 启动对账 | `AgentTurnStore.interruptAllActive` | 启动时把遗留活跃回合置 INTERRUPTED、遗留 PENDING 审批置 EXPIRED |
| 中断查询 | `AgentTurnStore.latestInterrupted` + `HiMateController` 端点 | 时间窗内最近一次 INTERRUPTED 回合 |
| 中断横幅 | `frontend/.../InterruptedTurnBanner.tsx` | 已展示「第 N 轮被中断」+「重新发送」+忽略 |
| 记忆窗口落盘 | `memory/FileChatMemoryStore`（ChatMemoryStore SPI，按 sessionId 懒加载） | 重启后首条消息自动灌回历史 |
| 孤儿工具修复 | `llm/MessageSanitizer` | 补 tool_call id、认领无主结果、**补中断合成结果**——断点续跑的首请求依赖它修复孤儿 tool_call |
| 自动续跑分段 | HiMateService 自动续跑（分段上限 20） | 续跑触发的长任务沿用既有分段机制 |

缺口（本计划要补的）：

1. 续跑动作：前端只有「重发原消息」，没有「从中断处继续」。
2. 续跑消息的意图豁免：续跑指令是短文本（如「继续」），直发会过 `IntentClassifier` 三道守门——**意图路由截胡事故（e734395）已证明短消息会被误分类**，续跑必须继承上一回合的场景语义，不重新分类。

## 三、方案设计

### 3.1 续跑链路（后端，已实施版）

不走独立端点，复用既有 `/chat/stream` 通道：`ChatRequest` 加 `resumeTurnId` 字段，`doChatStream` 在 `classifyIntent` 之前分流到 `resumeInterruptedTurn`：

- 校验 `resumeTurnId` 是本会话 24h 窗内的 INTERRUPTED 回合（`AgentTurnStore.findResumable`，会话/id 双重 SAFE_ID 校验）；不满足发 `RESUME_TURN_INVALID` 错误事件收尾；
- 模型档案不支持流式（demo 降级档案）→ `RESUME_NOT_STREAMING` 提示改用重新发送；
- 取中断回合的 `task_goal`（空回退 `user_message`，超长截 2000）拼「继续当前任务：…」消息——与预算耗尽的自动续跑同形态，天然命中 `isResumeLike`：新回合经 `startTurn` 继承链首目标（目标锚定每轮注入）、streamToken 保留未消化插话队列；
- 按存档 `family`（`agent_turns` 新列，chat/research）直派原链路——research 任务不降级成 chat 人设与预算；孤儿 tool_call 由 MessageSanitizer 合成中断结果兜底。

### 3.2 被否决的备选

前端横幅 quick-send 直发续跑文案（零后端改动）：会过意图分类器，正好踩回 e734395 的坑，且无法恢复 research 链路家族。已否决。

### 3.3 各中断场景的行为

| 中断时机 | 续跑行为 | 依据 |
|---|---|---|
| 纯文本回复中途 | 记忆含部分 assistant 输出，agent 接着写 | FileChatMemoryStore 已灌回 |
| 工具循环中（工具已执行完、结果未及回填） | 首请求存在孤儿 tool_call，由 MessageSanitizer 合成结果后正常续跑 | 净化层既有能力，需补测试 |
| 工具执行中（进程没了，工具本身也没跑完） | 同上；agent 从工具返回的中断合成结果判断需重做该步 | 同上 |
| Shell 审批等待中（AWAITING_APPROVAL） | 遗留审批已被启动对账置 EXPIRED；续跑后 agent 重新发起工具调用、重新弹审批——天然正确，无需额外处理 | `interruptAllActive` 既有语义 |
| 回合已被压缩过再重启 | 续跑指令落在摘要区之后，agent 基于摘要+指令继续，行为降级但可用 | AutoCompactingChatMemory 既有语义，验收项覆盖 |

### 3.4 前端改动（InterruptedTurnBanner）

- 新增主按钮「从断点继续」→ 调 resume 端点并走既有 SSE 订阅链路（与 send 同一条接收通道）；
- 「重新发送」保留为次按钮（进度无法判断/用户想重来时用）；
- 会话忙时隐藏逻辑沿用父级现状；点击后 dismissed，同一回合不再打扰。

## 四、边界与并发协调

- **多次中断**：只针对 `latestInterrupted` 返回的最近一次；更早的中断由时间窗自然淡出（沿用现有窗口常量）。
- **并发开发冲突**：本计划动 `HiMateService`（续跑分支）与 controller；当前工作区另有会话正在改 memory/`HiMateService` 一带（见未跟踪的 2026-12-06-PLAN-CONTEXT-ANCHOR.md 与 5 个 M 文件）。**动手前必须复查 git status，等对方落地或基于其结果 rebase，严禁回滚他人改动**（AGENTS.md 纪律）。
- **续跑风暴**：resume 端点幂等性——同一回合重复续跑时，第二次请求的孤儿 tool_call 已被首跑修复，净化层自然幂等；controller 层仍建议做「会话忙则 409」防双击。

## 五、验收清单

- [ ] 文本中途重启 → 续跑继续输出，不重复已给内容
- [ ] 工具循环中重启（含审批等待态）→ 续跑首请求无 InvalidRequest，工具重新发起、审批重新弹出
- [ ] 生图/研究类任务中断后续跑仍走原链路，未被意图分类器截胡（对照 e734395 场景回归）
- [ ] 中断回合被压缩后仍可续跑（摘要+指令模式，行为降级可用）
- [ ] 双击续跑/会话忙时 409，前端不炸
- [ ] 单测：sanitizer 孤儿工具修复的续跑场景、resume 跳过意图分类、AgentTurnStore 相关既有测试不回归
- [ ] 桌面壳真实安装实测一次重启续跑（发版纪律）

## 六、工作量估计

后端：resume 端点 + HiMateService 续跑分支（跳过意图分类）约 100-200 行；前端横幅按钮 + resume 调用约 50 行；单测若干。合计一天内。

## 附录：AgentScope 迁移评估摘要（2026-12-06）

- 直接依赖 LangChain4j：36 文件 8,793 行（后端 23,713 行的 37%）；薄适配层约 2,300 行可删，厚产品资产约 6,500 行（HiMateService 1671 / AssistantRegistry 852 / AutoCompactingChatMemory 765 / 工具域 2,219 / GLM 容错 518）换任何框架必须保留。
- 净节省乐观约 3,000-3,300 行（12-14%），同时需平移重写 2,000-3,000 行（SSE 映射、容错 hook 化、工具注解、MCP、StateStore 对接）。
- AgentScope Java v2.0.5 内置能力与三大痛点对齐（AgentStateStore 跨重启恢复 / CompactionMiddleware / HITL 审批），但 GLM 摘要超时类容错无实证。**结论：不为省代码迁移；若迁，先按下列清单 PoC，建议等 2.1 "Durable" 落地后重评**。
- PoC 验收六条：① 压缩触发时序可控性（对照 contextWindow×0.6+防抖语义）② GLM 摘要超时/空响应下压缩不死循环（五根因逐条对照）③ streamEvents 32 事件无损映射现有 SseEvent 协议 ④ 流式 2+ 轮回调线程 ThreadLocal 类问题是否存在 ⑤ AgentStateStore 对工具调用中途会话的恢复实测 ⑥ MCP 三 transport 实测。
