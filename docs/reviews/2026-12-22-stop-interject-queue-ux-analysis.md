# 停止 / 插话 / 收尾插话 / 排队 场景 UX 分析

日期：2026-12-22
范围：停止后再提问、生成中插话、收尾期插话、排队等待四个场景的页面闪屏与状态语义
结论：闪屏根因不在样式，在于「停止 → 再提问」时序窗口内前端状态机有 4 个互相打架的信号源

---

## 0. 场景清单（本文档逐一分析）

| 编号 | 场景 | 触发时机 | 用户预期 | 现状 |
|---|---|---|---|---|
| S1 | 点击停止后立即再提问 | 生成中点停止 → 马上发新消息 | 新消息立刻发出或明确排队，画面不跳 | 气泡闪一下消失再出现（根因 2） |
| S2 | 点击停止后画面冻结 | 生成中点停止 | 停止即冻结，不再冒字/冒气泡 | 3s 轮询可能把余热流接回来（根因 1） |
| S3 | 生成中插话（正常插话） | 流进行中发纯文本 | 不打断，气泡标「已插话」，模型下一轮看到 | 基本可用，但多条插话只有最后一条能标「已注入」（根因 5） |
| S4 | 收尾期插话 | done 已发出、锁未释放的窗口内发消息 | 明确排队，不丢消息 | 插话气泡出现→消失→变排队气泡（根因 3） |
| S5 | 排队等待（排队中 → 出箱发出） | 撞锁入发件箱 | 徽章就地变化，列表不跳动 | 出箱瞬间徽章消失 + 新气泡插入同帧（根因 4） |
| S6 | 观看端（另一窗口生成中）发消息 | 非 owner 窗口发送 | 入箱排队，不打断别人 | 走 enqueueQueued，无闪屏问题（对照场景） |
| S7 | 停止时存在未送达插话 | 停止时队列里有未消费插话 | 插话转正式消息补发 | 后端下发 undelivered，前端补发链路存在 |
| S8 | 自动续跑段与停止竞态 | 预算耗尽/瞬态错误后自动续跑 | 停止后不再被拉起 | 已修（commit f8edd3d，errAt 比对） |

---

## 1. 根因详析

### 根因 1：停止后 3s 轮询把余热流接回来（S2）

**链路**：
1. `abort()` 做三件事：abort 本地 fetch、`cancelSessionStream`、`dismissStream` 记时间戳（`useSSE.ts:63-76`）
2. 后端 `cancelStream` 置停止信号 + 掐断 LLM，但登记表条目要等收尾器 release 才出表（`HiMateService.java:1967-2029`）
3. `ChatWindow` 3s 轮询 `refreshActiveStreams()`，条目还在 → `activeStreams` 带该会话
4. `InputArea` 的 `useEffect`（`InputArea.tsx:195-208`）看到 `activeStreams` 有目标、`dismissedAt < startedAt` 不成立时 → `watchSession(sid)` → 新建影子气泡

**当前防线**：`dismissedAt >= target.startedAt` 毫秒比对。缺陷：
- 客户端与服务端时钟不一致时失效（`startedAt` 是服务端时间戳）
- `dismissedStreams` 存 localStorage，跨设备/刷新后时间基准可能漂移

**用户看到**：点停止后 3 秒内又冒出一个「正在生成」的气泡。

### 根因 2：停止后立即再提问 → 气泡删了又补（S1）

**链路**：
1. `send()` 先 `addMessage` 用户气泡（`InputArea.tsx:412-424`）
2. `streamChat` 再 `addMessage` assistant 占位气泡（`useSSE.ts:712-719`）
3. 撞余热锁 → 后端返回 `SESSION_BUSY` → `onBusyStopped` → `enqueueBusyMessage`（`useSSE.ts:678-681`）
4. `enqueueBusyMessage` 做两件事：`dropMessage(assistantId)` 删占位气泡 + `enqueueQueued` → `markUserQueued`
5. `markUserQueued` 找不到已有气泡（或找到了就地改 `queued:true`），但 assistant 占位气泡已删 → 列表少一条再补一条

**用户看到**：用户气泡闪一下消失、又出现一条一样的带「排队中」徽章。

**隐藏缺口**：后端 `SESSION_BUSY` 载荷带 `blockedByStopped` 字段（`HiMateService.java:1236-1237`），前端 types 声明了（`types/index.ts:365`）但**没有任何消费点**。本可用于区分「撞余热锁」与「撞正常锁」走不同 UI 路径。

### 根因 3：收尾期插话落回普通发送再撞锁（S4）

**链路**：
1. 流收尾期（done 已发、锁未放），`interject` 返回 `NO_ACTIVE_STREAM`（`HiMateService.java:1331-1337`）
2. `send()` 收到 `NO_ACTIVE_STREAM` 后**不 return**，落到下方普通发送路径（`InputArea.tsx:392-396` 只处理了非 NO_ACTIVE_STREAM 的错误）
3. 普通发送 → `streamChat` → 撞锁 → 走根因 2 的删补流程

**用户看到**：插话气泡出现 → 消失 → 变成排队气泡。

### 根因 4：出箱瞬间列表跳动（S5）

**链路**：
1. `drainOutbox` 出箱：`updateMessage(queued:false)` + `streamChat(head)`（`ChatWindow.tsx:111-118`）
2. `streamChat` 内 `addMessage` 新 assistant 气泡
3. 同帧发生：用户气泡徽章消失 + 新 assistant 气泡插入 → 列表高度变化 → 视觉跳动

**用户看到**：徽章消失瞬间列表跳动一下。

### 根因 5：多条插话只有最后一条能标「已注入」（S3）

**链路**：
1. `lastInterjection` 是单条记录（`chatStore.ts:278`：`Record<string, {messageId, round, ticketId}>`）
2. `markInterjected` 每次覆盖写（`chatStore.ts:1211-1214`）
3. `consumeInterjection(sid, round)` 只更新 `lastInterjection` 指向的那一条（`chatStore.ts:1270-1276`）

**用户看到**：连发两条插话，第一条永远停在「已插话」，第二条才变「已注入」。

---

## 2. 场景逐一分析记录

### S1 点击停止后立即再提问

- **触发**：生成中点停止 → 马上发新消息
- **现状链路**：`abort()` → `dismissStream` → 用户发消息 → `send()` → `streamChat` → 撞余热锁 `SESSION_BUSY` → `enqueueBusyMessage`（dropMessage + enqueueQueued）
- **问题**：用户气泡删了又补（根因 2）
- **期望**：用户气泡只上屏一次，状态徽章就地变化（排队中 → 已发出）
- **修复方向**：A2（发送路径统一「先占位、后分流」）+ B2（收尾期返回 CLOSING 而非 NO_ACTIVE_STREAM）

### S2 点击停止后画面冻结

- **触发**：生成中点停止
- **现状链路**：`abort()` → `dismissStream` 记时间戳 → 3s 轮询 `refreshActiveStreams` → `activeStreams` 仍带条目 → `InputArea` 自动 `watchSession`
- **问题**：3s 后可能冒出幽灵气泡（根因 1）
- **期望**：停止即冻结，后续任何迟到事件不得改变画面
- **修复方向**：A1（停止代次 epoch 替代毫秒比对）+ B1（后端停止时登记表条目立即出表）

### S3 生成中插话（正常插话）

- **触发**：流进行中发纯文本
- **现状链路**：`send()` → `ownerBusy && 无附件` → `interjectSession` → ok → `addMessage` 插话气泡 + `markInterjected`
- **问题**：多条插话只有最后一条能标「已注入」（根因 5）
- **期望**：每条插话独立对账，各自标「已注入」
- **修复方向**：A3（`lastInterjection` 改 Map<ticketId, ...>，`consumeInterjection` 批量标）

### S4 收尾期插话

- **触发**：done 已发出、锁未释放的窗口内发消息
- **现状链路**：`interject` 返回 `NO_ACTIVE_STREAM` → `send()` 落回普通发送 → `streamChat` 撞锁 → `enqueueBusyMessage`
- **问题**：插话气泡出现→消失→变排队气泡（根因 3）
- **期望**：明确排队，不丢消息，气泡不重建
- **修复方向**：A2 + B2（收尾期返回 `CLOSING` 错误码，前端直接入箱带原气泡 id）

### S5 排队等待（排队中 → 出箱发出）

- **触发**：撞锁入发件箱
- **现状链路**：`enqueueQueued` → `markUserQueued`（就地改 `queued:true`）→ `drainOutbox` 出箱 → `updateMessage(queued:false)` + `streamChat`
- **问题**：出箱瞬间徽章消失 + 新气泡插入同帧（根因 4）
- **期望**：徽章淡出，列表不跳动
- **修复方向**：C（徽章 transition + MessageList memo 白名单）

### S6 观看端（另一窗口生成中）发消息

- **触发**：非 owner 窗口发送
- **现状链路**：`streamChat` 判定 `active.ownerId !== getClientId()` → `enqueueQueued`
- **问题**：无闪屏问题（对照场景，验证 A2 改动不能破坏此路径）
- **期望**：入箱排队，不打断别人
- **修复方向**：A2 改动需保持 viewer 路径不变

### S7 停止时存在未送达插话

- **触发**：停止时队列里有未消费插话
- **现状链路**：`cancelStream` → `closeInterjectionGate` → `drainUnconsumedInterjections` → `hub.send(interjectionUndelivered)` → 前端 `markInterjectionsUndelivered` → 800ms 后 `interjection-undelivered` 事件 → `undeliveredHandler` 补发
- **问题**：补发走 `sendRef.current(it.text)`，若此时 `currentBusyRef.current` 为真则入箱；链路存在但依赖 800ms 延迟
- **期望**：插话转正式消息补发，不丢
- **修复方向**：A2 改动后需回归验证此链路（补发走新 send 路径）

### S8 自动续跑段与停止竞态

- **触发**：预算耗尽/瞬态错误后自动续跑
- **现状链路**：`error` 事件带 `autoResume` → `setTimeout` 派 `auto-resume` → `autoResumeHandler` 比对 `errAt` 与 `dismissedStreams`
- **问题**：已修（commit f8edd3d）
- **期望**：停止后不再被拉起
- **修复方向**：无需改动，回归验证即可

---

## 3. 修复方案总览

| 方案 | 内容 | 覆盖根因 | 改动量 |
|---|---|---|---|
| A1 | 停止代次 epoch 替代毫秒比对 | 根因 1 | 小 |
| A2 | 发送路径统一「先占位、后分流」 | 根因 2、3 | 中 |
| A3 | 插话状态按票据对账 | 根因 5 | 小 |
| B1 | 后端停止时登记表条目立即出表 | 根因 1 | 小 |
| B2 | 收尾期 interject 返回 CLOSING | 根因 3 | 小 |
| C | 徽章 transition + MessageList memo | 根因 4 | 小 |

详见 `docs/plans/2026-12-22-PLAN-STOP-INTERJECT-QUEUE-UX.md`。
