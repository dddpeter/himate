# KNOWN-ISSUE：收尾竞态导致插话静默丢失（气泡停在「已插话」，会话像卡死）

- **记录**：2026-12-09（Peter 实测反馈）；**2026-12-10 已修复**
- **状态**：✅ 已修（后端闸门根治 + 前端广播上屏/自愈兜底，详见下「修复实现」）
- **症状**：会话回复**快结束时**插话，气泡显示「已插话」，但此后没有任何下文——插话既没被模型看到、也没转正式消息补发，也没有任何失败提示，看起来像会话卡死。
- **设计预期（对照）**：最终作答轮注入的插话（没有下一轮）本应由流收尾器经 `interjection_undelivered` 事件下发，前端标「未送达」并自动补发为正式消息（InputArea.tsx:416 `undeliveredHandler`；仅当用户已抢先发起新回复时跳过自动补发）。即设计上「快结束的插话」≈ 自动转排队补发，不该无声消失。
- **初步怀疑根因（未验证）**：interject 准入只查 `streamHubs` hub 非空且非 userStopped（HiMateService.java:743-748）；而流收尾序列为 `drainUnconsumedInterjections`（:1375）→ 下发 undelivered 事件 → 后续 `clearInterjections`（:1341 一带）。若插话恰好落在 **drain 之后、clear 之前**的窗口：准入通过（hub 还在）→ 永不注入 → 被 clear 静默清空 → 无 undelivered 事件 → 气泡停在「已插话」，前端永远不补发。次级怀疑：`currentBusyRef` 残留 true 时 undeliveredHandler 跳过自动补发，气泡停在「未送达」但用户没注意到徽标。
- **修法候选**：
  1. 收尾序列加插话终查：clear 前再 drain 一次（drain 挪到 clear 前最后一刻），或 drain/clear 收进同一把锁，消灭「准入通过但被 clear 吞掉」的窗口；
  2. 兜底：前端对「已插话」气泡做超时检测（如流结束后 30s 仍无 consumed/undelivered 事件）→ 自动转「未送达」可手动重发；
  3. 与 PLAN-MULTI-CLIENT-SESSION 的插话收口（owner 校验 + 广播）一并重做时根治。
- **关联**：docs/plans/2026-12-09-PLAN-MULTI-CLIENT-SESSION.md（插话机制重做，修复可并入其 R1/R4）
- **修复时**：读 AssistantRegistry.injectInterjection / drainUnconsumedInterjections / clearInterjections 全链 + streamToken 收尾序列，先证实竞态窗口确实存在再动手；改动走 devtest.sh；回归「最终作答轮插话 → 未送达 → 自动补发」既有路径。

## 修复实现（2026-12-10）

**根因证实**：收尾序 `streamHubs.remove` 前的 `drainUnconsumedInterjections` 与 interject 准入（只查 hub 非空）之间确有竞态窗口——落在 drain 之后、hub 摘除之前的插话「准入通过但被吞」，无 undelivered 事件，气泡停在「已插话」。次级怀疑（前端 currentBusyRef 残留导致 undelivered 不补发）以 5s 自愈兜底覆盖。

### 后端（闸门根治）

- `AssistantRegistry` 新增插话闸门（`interjectionGates` ConcurrentHashMap<String, AtomicBoolean>）：
  - `openInterjectionGate`（流开工，streamToken 开头，无条件 set true）
  - `injectInterjection` 改 boolean：闸门关（gate 存在且为 false）时拒绝
  - `closeInterjectionGate`（CAS true→false，幂等）+ `removeInterjectionGate`（条目清理）
- `HiMateService.streamToken`：开工即 `openInterjectionGate`（与既有 clearInterjections 清残留同一处）；
- 收尾序（detach 前段）：`closeInterjectionGate` → drainUnconsumed → undelivered 事件 → `removeInterjectionGate`。闸门在 drain 之前关，此后到达的插话被 injectInterjection 拒绝，interject 返回 `NO_ACTIVE_STREAM`，前端走补发链路。
- cancelStream（叫停路径）同样先关闸再摘队列。
- `interject` 受理成功即经 hub 广播 `interjected` 事件（`{round, text}`），观看端同步上屏插话气泡（治 PLAN-MULTI-CLIENT-SESSION 问题 2 的画面分叉，插话气泡跨端可见）。
- 前缀拼装抽 `interjectionText()`（注入文本与展示文本解耦，广播带用户原文）。

### 前端

- `useSSE.ts`：新增 `interjected` 事件消费（观看端上屏）；`done` 事件后 5s 定时器调 `markInterjectionsStuck`（自愈兜底——5s 内无 consumed/undelivered 的挂起插话标未送达并 dispatch 补发事件，复用 InputArea 既有 `interjection-undelivered` 通道）。
- `chatStore.ts`：`addInterjectedMessage`（观看端上屏，插话端本地已有同文本气泡则幂等跳过）、`markInterjectionsStuck`（兜底自愈）。SsePayload 类型补 `text` 字段。
- `InputArea.tsx` send 路径：本地已有同文本插话气泡时不再加第二条（与广播回环幂等去重）。

### 验证

- `mvn -q compile`（Checkstyle 含 MethodLength 300 上限，streamToken 因注释+3 行超限，插话回合初始化抽 `resetInterjectionStateForTurn`）
- `AssistantRegistryTest.interjectionGateBlocksInjectionsAfterFinaleStarted`（新测试：开闸注入放行 → 关闸拒绝 → 幂等 → 新流重置）；13/13 绿
- `bash backend/devtest.sh`：120 tests 全绿（含 StreamHubStop/Join/Break、ChannelInboundDispatcher 相关）
- `frontend npm run build`：tsc + vite 全绿

### 与 PLAN-MULTI-CLIENT-SESSION 的边界

本修复独立成立（闸门单会话、单流）；多端插话 owner 校验/队列上限、插话气泡跨浏览器持久同步（broadcast 现只达同 hub 订阅端）仍在 PLAN 内后续做。本修复不引入 owner 概念——闸门语义与 hub 生命周期对齐，多端场景下闸门由流生命周期而非插话端决定。
