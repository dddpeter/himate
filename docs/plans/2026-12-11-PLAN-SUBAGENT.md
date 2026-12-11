---
AIGC:
  Label: "1"
  ContentProducer: 001191340100MA8QP9WJ5400000
  ProduceID: 68672b61-0f0d-4819-8aaf-132314ad401d:3608c559-1776-4f28-8922-e98670bce685
  ReservedCode1: ""
  ContentPropagator: 001191340100MA8QP9WJ5400000
  PropagateID: 68672b61-0f0d-4819-8aaf-132314ad401d:3608c559-1776-4f28-8922-e98670bce685
  ReservedCode2: ""
---
# PLAN-SUBAGENT · 子代理任务派生能力（吸收自 agentscope-java subagent 包）

> 版本：v1.0（2026-12-11） · 前置：PLAN-NATIVE-TOOLS 工具体系已上线；吸收评估已完成（2026-12-11 会话）
>
> 目标：为 HiMate 增加**模型自主派生子任务**能力——当前会话把一段独立工作交给一个新的子会话（子代理）执行，同步等待其完成后把最终结果收回上下文。参考 agentscope-java `subagent/SubAgentTool` 的语义（agent-as-tool、每会话独立实例），按 HiMate 已有链路重写。

## 0. 现状与复用判断

| 已有资产 | 状态 | 复用方式 |
|---|---|---|
| agentscope `SubAgentTool`（664 行）+ SubAgentConfig/Provider | 参考语义 | 只取「agent-as-tool、每任务独立会话」的语义骨架；**不复制代码**（reactor + 自研 Toolkit 体系，与 langchain4j 不兼容） |
| `HiMateService.chatStream(ChatRequest, SseEmitter, clientId)`（L928） | 官方唯一消息入口，内含排队/压缩/确认流/历史落库 | **子任务的执行引擎**：进程内直调，传入收集型 SseEmitter |
| `SseEvent.text/toolCall/toolResult/done/error/skill` 事件体系 | 完整 | `done(sessionId)` 即终态信号；收集 emitter 解析 `text` 聚合最终答案 |
| `DiscardingSseEmitter`（join 链路用） | 已有先例 | 同模式实现 `CollectingEmitter`（收集而非丢弃） |
| 回环凭证 `AgentTokenService`（token + `baseUrl()` 进程内可用） | 完整 | 备选路径 B（HTTP 回环自调）的鉴权基础；主路径 A 不需要 |
| `SessionMetaStore.upsertSessionWithProject` | 完整 | 子会话落库 + 继承父会话项目归属 |
| 同步等待用户交互先例：`ShellConfirmService.await`（ShellTools 确认流，120s 上限） | 已验证 | 子会话内确认卡等待沿用同模式 |
| 停止链路：`StopSignalRegistry` / `StopCheck.throwIfStopped` / `/chat/stream/cancel` | 完整 | 父停止 → 子取消传播 |
| `chatModeService.readOnly(sessionId)`（ask/plan 只读档） | 完整 | 只读档父会话拒绝派生（同 ShellTools.chatModeDenial） |

**已拍板（2026-12-11）**：①交互形态＝**同步等待**（拒绝后台任务+轮询）；②子会话**落库可见**（进 sessions 列表）；③**禁止子会话再派生**（深度恒为 1）。

## 1. 关键风险

1. **额度放大**：一次 `agent_task` 调用 = 一个完整 LLM 会话（多轮工具循环）。模型高频派生会快速烧额度。→ 三重闸：总开关（默认关）+ 全局并发上限（默认 3）+ 工具描述明示「仅在任务确实独立且耗时、拆给分身更高效时使用」。
2. **chatStream 完成语义**：`chatStream` 签名返回 void，内部可能异步提交。→ 实现时以 `SseEvent.done/error` 为唯一完成信号，收集线程 `latch.await(timeout)` 等待；实现前先核对 doChatStream 的线程模型，禁止假设同步返回。
3. **防递归注册表重启丢失**：内存 Set 重启后失效，子会话可能重新获得派生能力。→ sessions 表加 `origin` 列持久化，注册表启动时从 DB 重建。
4. **SESSION_BUSY 连锁**：子会话正在生成时派生会吃 BUSY。→ 工具直接返回明确错误文本（不重试，模型自行换路），与全局「不自动重试」口径一致。
5. **与标题升级契约冲突**：语义标题服务可能覆盖子会话标题。→ **不干预 title**（遵守「user > semantic > auto，重命名必须生效」契约），子会话身份靠 `origin` 列驱动前端徽标。

## 2. 设计定案

### 2.1 调用路径（主 A 备 B）

- **A（主）：进程内直调。** `SubagentTaskService` 注入 `HiMateService`，构造 `ChatRequest`（sessionId=子会话、message=任务文本）+ 自制 `CollectingSseEmitter`，直调 `chatStream`。复用全部官方链路（排队/压缩/工具/历史/标题），无网络层。
- **B（备）：HTTP 回环自调。** 若 A 撞上 chatStream 的线程模型限制（如必须绑定 HTTP 请求上下文），改走 `AgentTokenService.baseUrl()` + `POST /chat/stream` + `X-Agent-Token` 头，HttpClient 读 SSE。鉴权链路已验证可用（AuthFilter agentToken.matches 放行）。M1 首日定案，A 不通即切 B，两路径结果聚合代码共用。

### 2.2 工具面

`SubagentTools.agent_task`（langchain4j `@Tool`，挂 CHAT/RESEARCH 名单，落点 `builtinToolsFor`）：

| 参数 | 说明 |
|---|---|
| `message`（必填） | 派给子代理的完整任务描述；要求自包含（子会话看不到父会话上下文） |
| `profile_id`（可选） | 子代理用的模型档案；缺省=当前会话同档案（分身语义） |
| `timeout_seconds`（可选） | 同步等待上限；服务端钳制到 `agent.subagent.max-timeout-seconds`（默认 300） |

返回文本三要素：子会话 ID（供用户跳转查看全程）、执行摘要（轮次/时长/是否截断）、最终答案全文。异常返回错误文本（超时/已停止/BUSY/额度/开关关闭），不抛异常（对齐 ShellTools 风格）。

### 2.3 子会话规则

- 建 `SubagentTaskService.createSubSession(parentSessionId, taskText, profileId)`：生成 sessionId（SAFE_ID 规范）→ `upsertSessionWithProject`（继承父会话 project）→ `origin='subagent'` 落库 → 内存注册表登记。
- **防递归**：`AssistantRegistry.builtinToolsFor` 按「该会话是否在子代理注册表」决定是否挂 `agent_task`；注册表启动时从 `sessions.origin` 重建。子会话内模型问起时自然表现为「没有该工具」。
- **停止传播**：父流停止 → `StopCheck.throwIfStopped`（工具入口+等待循环内）→ 触发子会话 cancel（`/chat/stream/cancel` 对应 service 方法）→ 工具返回「已停止，子任务已取消」。
- **确认流**：子会话内危险命令确认卡在**子会话窗口**正常呈现（前端 join 子会话流即可见），工具同步等待回执，超时按拒绝处理——不跨会话转发确认卡（避免多窗口混乱）。
- **消息可见性**：子会话窗口实时流用既有 `joinStream`，零前端改动。

### 2.4 存储变更

`sessions` 表加列 `origin TEXT NOT NULL DEFAULT ''`（`addColumnIfMissing` 幂等，对齐 agent_turns.task_goal 先例）。`''`=正常会话，`'subagent'`=子任务。列表 API 透传 origin，前端徽标渲染。

## 3. 里程碑

### M1 编排核心：SubagentTaskService（后端，~250 行）

- `CollectingSseEmitter`：解析 SseEvent 各事件——`text` 追加答案、`toolCall/toolResult` 计轮次、`done` 释放 latch、`error` 记录失败原因、compaction/skill 静默
- `agent_task` 编排：开关/并发闸 → 只读档拒绝 → 建子会话 → 直调 chatStream → `await(timeout, stopSignal)` → 取消清理 → 结果聚合返回
- 超时兜底：latch 超时后调 cancel 取消子流，返回「超时+已完成部分+子会话 ID」
- 每会话并发 1：同父会话重复派生直接返回「已有子任务在跑」；全局闸默认 3
- 交付即含**编排单测**（结果聚合/超时判定/防递归判定/并发闸均为纯函数或 mock HiMateService）

### M2 工具挂载与递归防护

- `SubagentTools`（@Component）+ `agent_task` @Tool 定义；挂 CHAT/RESEARCH（HallucinatedToolRecovery 名单随 builtinToolNames 自动覆盖）
- `builtinToolsFor` 子会话分支（不挂 agent_task）
- `SubagentSettings`：开关/上限/超时存 SQLite `app_config`（键 `agent.subagent.*`），运行时读取即时生效（对齐 ShellSettings 模式）

### M3 前端可见性

- 会话列表按 `origin` 渲染「子任务」徽标；子会话点开正常看流（join 已有，无需改动）
- **kimi-webbridge 实测**（页面行为不能只看代码下结论）：派生→列表出现徽标→子窗口实时流→父窗口收结果，全链路截图留档

### M4 设置面与验收

- 「设置 → 本地工具」区新增子代理卡片：总开关 / 全局上限 / 默认超时（四态指示沿用现有 UI 语言）
- 验收清单见 §5；全绿后补 `docs/history` 归档记录

## 4. 明确不做（v1）

- **多轮续聊**（agentscope 的 `session_id` 续会话语义）：v1 单发即收；子会话在 UI 可见，用户可手动追问，代价可控
- **后台任务 + 轮询形态**：已拍板同步等待
- **子会话定制工具集/系统提示词**：沿用家族默认（CHAT 全套），防递归是唯一差异
- **跨实例派生 / 派生到飞书渠道**：子会话只在本实例 CHAT 链路
- **并行多子任务编排**（一次派多个再汇总）：v1 每父会话并发 1；模型若需多任务可顺序派生

## 5. 验收清单

- [ ] 父会话「派个分身去整理 XX」→ `agent_task` 触发 → 子会话进列表（徽标）→ 父收到结果全文 + 子会话 ID
- [ ] 子会话内无 `agent_task` 工具（模型确认无法再派生），重启后仍无（origin 列恢复）
- [ ] 父会话停止 → 子流即时取消，工具返回已停止说明，子会话无孤儿流（/chat/streams/active 无残留）
- [ ] 超时路径：子任务超时被取消，父收到超时+部分信息
- [ ] 只读档（ask/plan）父会话派生被拒，提示先切回执行档
- [ ] 子会话内危险命令确认卡在子会话窗口呈现，批准/拒绝/超时三态流转正确
- [ ] 总开关关闭时工具返回未开启提示（不注册进幻觉恢复名单也不炸）
- [ ] 编排单测 + 工具单测全绿；kimi-webbridge 页面实测通过
