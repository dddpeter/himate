# Pi subagent 契约 × HiMate 现状差距表

> 日期：2026-12-23 · 性质：评估（只读，未改代码）· 对照源：`D:\code\pi\apps\p2\plugins\subagents\`（tools.ts 769 行、contract.ts 143 行）

## 一、先纠正一个口径

Pi 的 `subagent` 工具实际是 **9 个 action**，不是 6 个（tools.ts:423-433）：
`spawn / send / configure / stop / archive / restore / answer / status / models`

## 二、Child schema 对照

| Pi `Child` 字段 | 语义 | HiMate 对应物 | 差距 |
|---|---|---|---|
| `name` | 子代理名（一次性 agent 则是 label） | 无 | **缺** |
| `kind: "agent"` | 一次性只读 agent，不上侧栏 | 无 | **缺** |
| `callId` | 一次性 agent 的嵌套调用 ID | 无 | **缺** |
| `archived` | 归档隐藏，仍可用 | 无 | **缺** |
| `conversationId` | 子代理自己的会话 ID | `sessionId`（但子代理无独立会话） | **缺** |
| `model` / `thinkingLevel` | 可独立指定 | `ModelProfileCatalog` 已有档案体系 | **可复用**，缺「按子代理绑定」 |
| `tools: string[]` | 工具白名单 | `builtinToolsFor(Family)` 按家族整包给 | **缺细粒度白名单** |
| `location: {env, cwd}` | 独立工作目录/机器 | 会话有 `cwd`，无子级 location | **缺** |
| `lastEntryId` / `updatedAt` | 活动排序 | 无 | **缺** |
| `failure: {reason, detail}` | 失败原因 | `AgentTurnStore` 有 `error` 列（500 字） | **部分有** |

## 三、9 个 action 对照

| action | Pi 语义 | HiMate 现状 | 差距等级 |
|---|---|---|---|
| `spawn` | 起子代理 + 发首条消息 | 无 | **缺**（核心） |
| `send` | 追问；`followUp` 排队而非打断 | 无 | **缺**（追问是子代理最有价值的用法） |
| `configure` | 改模型/思考/工具/位置，仅 idle 时改位置 | 无 | **缺** |
| `stop` | 中止当前工作，仍可用 | `RuntimeEntry.stoppedAtStamp()` 会话级叫停 | **可复用**，需按子代理粒度 |
| `archive` / `restore` | 停止并隐藏 / 恢复 | 无 | **缺**（纯 UI 态，可后置） |
| `answer` | 取最近完成的回答 | 无 | **缺** |
| `status` | 列子代理及 working/idle | `runtimeStreams` 登记表（会话级） | **可扩展** |
| `models` | 列有凭证的模型 | 设置页已有档案管理 | **已有**，缺工具入口 |

## 四、基座复用盘点

| HiMate 基座 | 能否承接 subagent | 说明 |
|---|---|---|
| `AgentTurnStore`（agent_turns 表） | ✅ 高度契合 | 已有 RUNNING/AWAITING_APPROVAL/COMPLETED/FAILED/INTERRUPTED 状态机、`family` 列、`pendingTools`、`approvals`。加一行 `parent_turn_id` 即可表达父子 |
| `RuntimeEntry` + `runtimeStreams` | ⚠️ 需改 | 按 sessionId 互斥；子代理需独立 key（如 `sessionId#child`）或独立登记表 |
| `FileChatMemoryStore` / `MemoryCheckpointStore` | ✅ 天然隔离 | 按 sessionId 分目录，子代理开新 sessionId 即独立记忆 |
| `StreamHub` | ⚠️ 需改 | 按 sessionId 订阅；子代理事件需路由到父会话或独立频道 |
| `builtinToolsFor(Family)` | ⚠️ 需扩 | 现在按 CHAT/RESEARCH/DOCQA 整包给；需加 `Family.SUBAGENT` 或工具白名单过滤 |
| `tryLockSession` | ⚠️ 需绕 | 子代理复用父 sessionId 会撞 SESSION_BUSY |
| `A2aClient`（出站 ≤120s 同步） | ✅ 参考实现 | 已有「独立 agent + context_id 续聊」语义，是 subagent 的跨进程版 |

## 五、Pi 有而 HiMate 不该抄的

| Pi 设计 | 不抄的理由 |
|---|---|
| `context: "inherit"` | HiMate system 注入 20K（AGENTS.md + 记忆折叠 + hooks），继承代价远高于 Pi 的极简 harness |
| 跨机 `env` / worktree location | 单机桌面版无此场景 |
| 5000 子代理的分页列表 | 单用户触发不到 |
| Discord 每线程一子代理 | 无此通道 |

## 六、结论与建议路径

**HiMate 缺的不是基座，是「子代理是一等对象」这一层。** `AgentTurnStore` 的状态机、`FileChatMemoryStore` 的隔离、`RuntimeEntry` 的叫停都已就位，缺的是：

1. `agent_turns` 加 `parent_turn_id` + `child_name` 两列
2. `Family.SUBAGENT` + 只读工具白名单（grep/readFile/listDir/web_search）
3. 独立线程池 + 父回合 join 等齐（不碰会话锁）
4. 返回摘要 ≤2K 回父上下文，原文落 `D:\data\files\scout-*.md`

**最小可用版 = spawn + status + answer 三个 action**（约 2 天）。
`send`（追问）是第二优先级——没有它子代理只是一次性函数调用。
`configure / archive / restore / models` 可后置。

## 七、未验证项

- 子代理并行时 magpie/trae 网关的限流阈值（未实测）
- `AgentTurnStore` 加列对 `AgentTurnReconciler` 对账逻辑的影响（未读对账器全文）
- 前端 StreamHub 多路订阅的改造量（未读 StreamHub 全文）
