# PLAN-SESSION-BUSY-QUEUE：SESSION_BUSY 静默盲重试改为可见排队

> 状态：已执行完毕（2026-12-15，npm run build 全绿；手动场景待桌面版实测）
> 日期：2026-12-15
> 优先级：P1（用户可见的体验缺陷：闪屏）

## 0. 背景与根因

**现象**（2026-12-14 20:37 日志）：后端连续多次返回
`SESSION_BUSY（blockedByStopped=true）`，前端每收到一次就闪屏一次。

**根因链路**（`frontend/src/hooks/useSSE.ts`）：

```
streamChat 发出 → 后端撞余热锁返回 SESSION_BUSY
→ error 事件把 assistant 占位气泡污染成错误卡（updateMessage 写 error/errorCode）
→ busy 回调 dropMessage 删掉占位气泡（防错误卡堆积，评审 P0-1）
→ silentRetryAfterStop 盲重试（800ms 起指数退避，上限 5 次）
→ 重发的 streamChat 再建新占位气泡 → 再撞锁 → 再删 → 再建……
```

一删一建就是一次列表跳动；日志里 N 次 SESSION_BUSY = 前端闪 N 次。

**设计矛盾**：2026-12-06 用户反馈「继续要立马响应」，静默重试因此而生；
但盲重试没有任何可见排队 UI，气泡闪烁是它的直接代价。后端
`blockedByStopped=true` 的本意就是「前端排队等收尾」，前端缺的正是
**可见排队**，而不是更快的盲打。

## 1. 方案总览

复用现成的**观看端发件箱排队**（`pendingOutbox` + `queued` 徽章 +
`drainOutbox` 出箱），把 busy 路径从「删气泡 + 盲重试」改为「转正式排队」：

- 用户消息原地挂「排队中」徽章（行内 meta，不引起列表 re-mount）→ 零闪烁循环
- assistant 占位气泡仍删除（流已关闭，无人再喂事件，挂着就是永久假动画）
  ——接受一次轻微跳动，不再循环闪
- FIFO 保序：原盲重试方案下两条排队消息各自退避、并发撞锁，发出顺序不保证；
  发件箱天然串行
- 出箱由「3s 常驻轮询 + 入箱后 1s 快速探测」双驱动，锁一空秒级发出，
  兼保「立马响应」

## 2. 改动清单

### 2.1 `hooks/useSSE.ts`（主战场）

a) **error 分支防污染**：`consumeSSE` 的 `case 'error'` 里，
   `payload.code === 'SESSION_BUSY'` 时置 `errored = true`（防流关闭兜底
   给气泡填 EMPTY_REPLY）但**不** `updateMessage` 写错误内容——气泡保持
   原样，由 streamChat 侧收尾处理。

b) **busy 回调改造**：`streamChat` 内 `onBusyStopped` 回调（原
   `dropMessage + silentRetryAfterStop`）改为：
   ```
   dropMessage(assistantId, sid)          // 占位气泡仍删（一次性）
   enqueueOutbox(sid, req)                // 转正式排队（localStorage 持久化）
   user 气泡挂 queued: true               // id 复用 clientUserMessageId
   启动快速探测（见 e）
   ```
   user 气泡挂徽章逻辑与 viewer 分支（现 636–663 行）同构——抽本地 helper
   `markUserQueued(sid, req)` 复用，viewer 分支一并改用。

c) **watching 分支同改**：`watching === true` 时（锁被上一条流占用回落
   观看）与 busy 回调同款处理。注意观看模式已消费旧流尾流，出箱条件里的
   `busySessions`/`activeStreams` 判定天然兼容。

d) **删除盲重试机器**：`silentRetryAfterStop` 函数（~50 行）、`watchRetries`
   ref、5 次上限错误卡路径、`consumeSSE` 的 `onBusyStopped` 参数链全部
   删除。

e) **快速探测**：入箱后以 1s 间隔调 `refreshActiveStreams()` + 尝试出箱，
   锁空立即发出；探测自终止条件：箱子该会话条目清空，或持续超过 15s
   （对应后端废弃看门狗 15s 放锁承诺，兜底防探测打转）。与 3s 常驻轮询
   双驱动——`dequeueOutbox` 同步原子，天然防并发双发。

### 2.2 `components/Chat/ChatWindow.tsx`（drainOutbox 出箱守卫）

- `stillStreaming` 判定排除 `closing: true` 条目（收尾期残留不再多卡一拍）
- **叫停守卫**：出箱前查 `dismissedStreams[sid] > 条目._enqueuedAt` →
  弃发（dequeue 后丢弃），清徽章 + 补一条「已因停止操作取消」提示气泡
  （对齐原 silentRetryAfterStop 的再叫停语义）
- **超时守卫**：出箱时 `now - 条目._enqueuedAt > 60s` → 弃发，清徽章 +
  补错误卡「排队超时，请重新发送」（对齐原 5 次重试 ~28s 必有反馈的兜底
  语义；可见排队本身即反馈，放宽至 60s 只防「永远排队中」）

### 2.3 `stores/chatStore.ts`（箱子容量与水合）

- **enqueueOutbox 去重豁免**：按 `clientUserMessageId` 去重——同 id 条目
  已在箱中则不重复入、不占容量、保留最早 `_enqueuedAt`（出箱撞锁重入、
  viewer 路径重复入箱均不再挤掉更早的用户消息；容量 5 上限与挤旧提示
  对「真新消息」保持不变）
- **启动水合**（修现状缺口：outbox localStorage 只写不读）：init 时扫
  `chat-demo-outbox-*` 键恢复 `pendingOutbox`。超期条目（`_enqueuedAt`
  距今 > 24h）不在此处丢弃——**超期判定统一延后到 drainOutbox 出箱时**
  （此时徽章与箱内条目一一对应，永不悬死；水合只管恢复）
- **徽章延迟清理**：updateMessage 对未加载会话的行为实现时确认；若只落
  当前会话，则弃发清徽章时记 `pendingBadgeClear`（sid+消息 id）清单，
  `loadMessages`/切换会话时应用——防「排队中」徽章悬死

### 2.4 `components/Chat/MessageItem.tsx` + `types/index.ts`（文案与类型）

- 徽章 tip：「当前会话在另一窗口生成中，本条排队等待自动发出」→
  「当前会话正在处理上一条回复，本条排队等待自动发出」（语义扩展：
  另一窗口占用 / 本端余热收尾均适用）
- `ChatRequest` 加可选 `_enqueuedAt?: number`（前端专用透传字段，随
  body 上行后端 Jackson 未知字段容忍——`clientAssistantId` 已有先例）
- `Message.queued` 注释同步扩义

## 3. 不动的部分

- **后端零改动**：`blockedByStopped` 判定、SSE 载荷、看门狗承诺原样
- steer 打断、插话、auto-resume、观看端自动接入逻辑不变
- viewer 排队路径语义不变（只是 enqueueOutbox 内部多了去重）

## 4. 隐患对策矩阵（评审讨论逐条落位）

| # | 隐患 | 对策 | 落点 |
|---|---|---|---|
| 1 | 「立马响应」变慢（3s 轮询 ×2 相位） | 入箱后 1s 快速探测，锁空即发 | 2.1e |
| 2 | 仍会闪一次 | assistant 占位必须删（流死无人喂事件）；从 N 次循环闪降为 1 次跳动 | 2.1b |
| 3 | 再叫停管不住排队消息 | dismissedStreams 晚于入箱时刻 → 弃发+清徽章+提示 | 2.2 |
| 4 | 锁挂死时无限等待无反馈 | 出箱时 60s 超时 → 弃发+错误卡 | 2.2 |
| 5 | 刷新页面徽章悬死/箱子丢失 | 启动水合 outbox（修「只写不读」现状缺口）+ 超期判定延后到出箱 | 2.3 |
| 6 | 出箱撞锁重入挤掉更早用户消息 | clientUserMessageId 去重豁免容量 | 2.3 |
| 7 | closing 条目挡出箱多卡一拍 | stillStreaming 排除 closing | 2.2 |
| 8 | EMPTY_REPLY 兜底污染排队气泡 | SESSION_BUSY 置 errored 不写内容 | 2.1a |

## 5. 验证

- `cd frontend && npm run build`（tsc -b && vite build，含 SCSS 编译期校验）
- 手动场景（桌面版真实安装环境）：
  1. 生成中再发一条 → 徽章「排队中」、无错误卡、无闪烁循环；上一条收尾后
     ~1–2s 自动发出
  2. 生成中**叫停**再发 → 同上（blockedByStopped 路径，对应日志场景）
  3. 排队等待中再次叫停 → 该条不发，提示「已因停止操作取消」
  4. 排队中刷新页面 → 徽章保留、箱子水合恢复，收尾后照常发出
  5. 等待期连发多条 → 徽章逐条亮起，FIFO 顺序串行发出，不挤旧
  6. 后端锁真挂死（模拟）→ 60s 内转错误卡，不再无限「排队中」

## 6. 风险与回滚

- 出箱双驱动并发：`dequeueOutbox` 同步原子兜底，风险低
- `_enqueuedAt` 上行后端：Jackson 未知字段容忍先例在，风险低
- 回滚：单 commit 改动（前端 5 文件），revert 即回盲重试现状
