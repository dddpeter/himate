# PLAN-CONTEXT-RING-FIX：聊天窗口底部上下文指示修复

> 2026-12-15 排查定稿。目标组件：`frontend/src/components/Chat/ContextRing.tsx`（输入框工具栏右侧环形图 + 用量文字）。

## 背景

数据链路：模型真实用量（per-round input+output 锚点）→ `AutoCompactingChatMemory.realContextTokens` → `AssistantRegistry.contextTokens()` → SSE `usage` 事件 `contextTokens` → useSSE 挂到 assistant 消息 → ContextRing 取「最近一条带 usage 的消息」。

排查发现 3 个问题（按严重度排）：

### P1 跨会话残留（必修，必现）

- `ContextRing.tsx:30-39`：`lastUsageRef` 在当前会话无 usage 消息时**不清空**，持续显示旧值。
- `ChatWindow.tsx:363`：`<InputArea />` 无 key，切会话不重建组件，ref 跨会话存活。
- 症状：A 会话聊过（30k/128k）→ 切到 B 会话 → 环仍显示 A 的占用。B 是新会话时误导最重。
- 同源连带场景：`clearSession`（chatStore.ts:1379）清空 messages 后 ref 同样残留。

### P2 busy 判定失真

- `ContextRing.tsx:27-28`：`useChatStore.getState().streamingSessions` 非响应式读取，流式呼吸动画状态更新靠碰运气；
- 把「任意会话 busy」当「本会话 busy」，多会话并行时失真。

### P3 悬停百分比口径偏小（说明性修补，不动数据）

- `pct = contextTokens / contextWindow`，但分子（末轮锚点）不含 system prompt、工具定义等固定开销，数值系统性偏小。
- 分母变动（锚点计入固定开销）会连带影响压缩触发线，本计划不动后端，只补文案说明。

## 修复方案

### P1 → 纯派生，删 ref（最小改动）

`lastUsageRef` 删除，改为每次 render 直接从 `messages` 倒序找最近一条 usage（现有 33-38 行逻辑保留，仅去掉 ref 读写）：

- messages 无 usage（新会话/刚清空/旧会话未聊）→ 环退回「无 usage」态：只显示环、无数字——正是正确行为；
- 顺带修好 `clearSession` 残留与「删除带 usage 的消息」两个连带场景；
- 性能：倒序扫描通常数条内命中，长会话最坏 O(n) 属性访问，可忽略。

### P2 → 响应式订阅 + 本会话过滤

- `busy` 改为 `useChatStore((s) => !!s.busySessions[s.sessionId] || !!s.streamingSessions?.[s.sessionId])`（具体字段名以 store 实测为准：`streamingSessions` 是否按 sessionId 键控需在实现时确认，若它只是计数表则保留全局口径但改成响应式订阅）。

### P3 → 悬停文案补口径

- 悬停明细加一行小字：「按服务端记忆窗口水位计算，不含系统提示与工具定义的固定开销」。

## 不做什么

- 不动后端 usage 事件与 `estimatedTokens()` 口径（压缩触发线共用该锚点，改动影响面大）；
- 不给 `<InputArea />` 加 key 强制重建（治标且代价大）；
- 不动 `mergeMessages` 的 usage 合并逻辑（排查确认「缺则补」语义正确）。

## 验收

1. A 会话聊一轮（环显示数字）→ 切新会话 → 环**无数字**、中性态；切回 A → 数字恢复；
2. 会话内发消息流式期间 → 环呼吸动画正常且随 usage 事件实时更新；
3. `cd frontend && npm run build` 通过；
4. 手动清空会话消息 → 环回空态。

## 预计工作量

实现 + 构建验证约 15 分钟。不涉及后端，无需跑 mvn。
