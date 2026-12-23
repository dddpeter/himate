# PLAN：停止 / 插话 / 收尾插话 / 排队 UX 修复

日期：2026-12-22
分析文档：`docs/reviews/2026-12-22-stop-interject-queue-ux-analysis.md`
目标：消除「停止 → 再提问」时序窗口内的页面闪屏，统一插话三态语义，排队徽章就地变化不跳动

---

## 1. 背景与问题

四个场景存在闪屏/状态错乱，根因 5 条（详见分析文档 §1）：

| 根因 | 场景 | 一句话 |
|---|---|---|
| R1 | S2 停止后画面冻结 | 3s 轮询把余热流接回来，冒幽灵气泡 |
| R2 | S1 停止后立即再提问 | 用户气泡删了又补 |
| R3 | S4 收尾期插话 | 插话气泡出现→消失→变排队气泡 |
| R4 | S5 排队出箱 | 徽章消失 + 新气泡插入同帧，列表跳动 |
| R5 | S3 多条插话 | 只有最后一条能标「已注入」 |

---

## 2. 设计目标

1. **停止 = 立即冻结画面**：点停止那一刻，该会话 UI 进入「已停止」终态，迟到事件不得改变画面。
2. **停止后再提问 = 新回合，零闪烁**：用户气泡只上屏一次，状态徽章就地变化（排队中 → 已发出），不删不补。
3. **插话三态可见**：已插话（等待注入）→ 已注入（模型看到）→ 未送达（自动转正式消息），状态就地迁移，气泡不重建。
4. **排队是「延迟发送」不是「失败重试」**：排队气泡与普通气泡同构，只多一个徽章。

---

## 3. 改动清单

### A1：停止代次 epoch 替代毫秒比对（修 R1）

**文件**：`frontend/src/stores/chatStore.ts`、`frontend/src/components/Chat/InputArea.tsx`

**现状**：`dismissedStreams: Record<string, number>` 存停止时刻毫秒戳，与 `activeStreams[].startedAt` 比对（`InputArea.tsx:202-203`）。

**改法**：
- 新增 `stopEpoch: Record<string, number>`（每次 `abort()` 自增），`dismissStream` 同时写 epoch。
- `InputArea.tsx:195-208` 的 `useEffect` 改为：`activeStreams` 条目 `startedAt <= stopEpoch` 时直接过滤，不依赖毫秒比对。
- `watchSession` 的 `onWatching` 回调加 epoch 校验，不匹配直接 abort 不建气泡。

**验收**：点停止后 10s 内不再出现任何新气泡/spinner。

### A2：发送路径统一「先占位、后分流」（修 R2、R3）

**文件**：`frontend/src/components/Chat/InputArea.tsx`、`frontend/src/hooks/useSSE.ts`

**现状**：`send()` 是「先插话 → 失败落普通发送 → 撞锁排队」三级瀑布，每级都可能删补气泡。

**改法**：
1. `send()` 开头 `addMessage` 用户气泡（id=userMsgId），**只上屏一次**。
2. 路由判定：
   - `ownerBusy && 无附件` → `interjectSession`
     - `ok` → `updateMessage(userMsgId, {interjected:true, interjectionId})`
     - `NO_ACTIVE_STREAM` / `CLOSING` → **不落普通发送**，直接 `enqueueQueued(sid, {..., clientUserMessageId: userMsgId})`
     - 其他错误 → `updateMessage(userMsgId, {sendFailed:true})` 原地提示
   - 否则 `streamChat({..., clientUserMessageId: userMsgId})`
     - 撞锁 → `onBusyStopped` 只做 `enqueueQueued`，**不 dropMessage**（气泡已在屏上）
3. `streamChat` 里 `addMessage` assistant 占位气泡改为：`req.clientUserMessageId` 对应气泡已存在则跳过。
4. `enqueueBusyMessage` 删掉 `dropMessage` 调用。

**验收**：停止后立即发消息，用户气泡全程只出现一次，无消失/重现。

### A3：插话状态按票据对账（修 R5）

**文件**：`frontend/src/stores/chatStore.ts`

**现状**：`lastInterjection` 单条记录，`consumeInterjection` 只更新最后一条。

**改法**：
- `lastInterjection: Record<string, Map<string, {messageId: string; round: number}>>`（key 为 ticketId）。
- `markInterjected` 写入 Map。
- `consumeInterjection(sid, round)` 遍历所有 `round <= current` 的票据批量标 `interjectedConsumed: true`。

**验收**：连发两条插话，两条都能各自变「已注入」。

### B1：后端停止时登记表条目立即出表（修 R1）

**文件**：`backend/src/main/java/top/dddpeter/himate/service/HiMateService.java`

**现状**：`cancelStream` 里 `runtimeStreams.remove(sid)` 要等收尾器 release 才执行。

**改法**：`cancelStream` 中在 `hub.completeAll()` 之前 `runtimeStreams.remove(sid)`（注意保留 `stoppedTurns` 标记，确保窗口内撞锁仍走 `blockedByStopped`）。

**验收**：停止后 3s 轮询立刻看不到该会话条目。

### B2：收尾期 interject 返回 CLOSING（修 R3）

**文件**：`backend/src/main/java/top/dddpeter/himate/service/HiMateService.java`

**现状**：`interject` 在 `closing` 窗口返回 `NO_ACTIVE_STREAM`（`HiMateService.java:1331-1337`）。

**改法**：`closing` 窗口返回 `error: "CLOSING"`，前端据此直接入箱（带原气泡 id），不再落回普通发送撞锁。

**验收**：收尾期插话，气泡不消失，直接变「排队中」。

### C：徽章 transition + MessageList memo 白名单（修 R4）

**文件**：`frontend/src/components/Chat/MessageItem.tsx`、`frontend/src/components/Chat/MessageList.tsx`、`frontend/src/index.scss`

**改法**：
- `.message-item__queued` 加 `transition: opacity .15s`，消失时淡出而非瞬删。
- `MessageList` 对 `queued`/`interjected` 类 meta 变化做 `memo` 白名单，避免整条气泡重渲染。

**验收**：出箱瞬间徽章淡出，列表无跳动。

---

## 4. 实施顺序

| 阶段 | 内容 | 预计 | 依赖 |
|---|---|---|---|
| P1 | A2 + B2 | 半天 | 无 |
| P2 | A1 + B1 | 半天 | 无 |
| P3 | A3 + C | 半天 | 无 |

P1 解决最高频场景（停止后再提问闪屏），P2 解决幽灵气泡，P3 收尾。

---

## 5. 回归验证清单

- [ ] S1 停止后立即再提问：用户气泡只出现一次，无闪屏
- [ ] S2 停止后 10s 内无新气泡/spinner
- [ ] S3 连发两条插话，两条都能标「已注入」
- [ ] S4 收尾期插话，气泡不消失直接变「排队中」
- [ ] S5 排队出箱，徽章淡出无跳动
- [ ] S6 观看端发消息仍走 enqueueQueued，不打断 owner
- [ ] S7 停止时未送达插话仍能补发
- [ ] S8 自动续跑停止竞态不回归（commit f8edd3d 已修）

---

## 6. 风险与回滚

- **A2 改动面最大**：`send()` 是核心路径，需回归 S6/S7/S8 三个对照场景。回滚方式：`git revert` 对应 commit。
- **B1 出表时机提前**：需确认 `stoppedTurns` 标记在 `runtimeStreams.remove` 后仍能正确触发 `blockedByStopped` 路径。单测覆盖。
- **A3 Map 结构变更**：`lastInterjection` 持久化字段需兼容旧格式（读时做迁移）。

---

## 7. 涉及文件

**前端**：
- `frontend/src/hooks/useSSE.ts`
- `frontend/src/stores/chatStore.ts`
- `frontend/src/components/Chat/InputArea.tsx`
- `frontend/src/components/Chat/ChatWindow.tsx`
- `frontend/src/components/Chat/MessageItem.tsx`
- `frontend/src/components/Chat/MessageList.tsx`
- `frontend/src/index.scss`

**后端**：
- `backend/src/main/java/top/dddpeter/himate/service/HiMateService.java`
- `backend/src/main/java/top/dddpeter/himate/service/AssistantRegistry.java`（如需新增 CLOSING 错误码）
