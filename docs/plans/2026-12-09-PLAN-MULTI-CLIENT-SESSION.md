# PLAN-MULTI-CLIENT-SESSION — 同一会话多端打开的统一并发机制

> 2026-12-09 立项。状态：规划定稿，待实施。
> 背景：多个客户端（多浏览器 / 桌面+浏览器 / 同浏览器多窗）连同一个 sidecar 后端打开同一会话时，后进入的端未被有效约束：可插话、消息 5 次退避后丢失、插话与各端画面分叉。本计划把「多端同会话」定为一套统一模型（身份 / 权限 / 画面 / 排队），插话只是其中一个漏洞口。

## 1. 问题全景（不止插话）

| # | 症状 | 危害 |
|---|---|---|
| 1 | 多端同时插话，互相矛盾的指示全部塞进 agent 每轮出站请求尾部 | 任务方向打架；插话队列无上限积压 |
| 2 | 插话气泡只写在插话端本地，不发广播 | 发起端/其他观看端看不到插话，画面分叉 |
| 3 | 观看端发普通消息 → SESSION_BUSY → `silentRetryAfterStop` 退避重发，**5 次后报错丢失** | 用户输入凭空蒸发 |
| 4 | 观看端 join 时只重放正文文本（replayBuffer 是 StringBuilder） | 后接入端看不到此前的思考/工具轨迹/轮次徽章 |
| 5 | 停止/确认无 owner 概念（现状碰巧合理：刹车+拍板全员可用） | 保留现状，但需测试钉住防回归 |

## 2. 现状机制盘点（2026-12-09 已核实，带定位）

1. **会话锁**：`tryLockSession` AtomicBoolean CAS（HiMateService.java:169）；撞锁返回 SESSION_BUSY（:658-677）——「发消息」在服务端已互斥，锁只防并发回合，不管插话。
2. **观看接入**：`joinStream`（:1142）→ `StreamHub.join`（StreamHub.java:90）有序重放**仅正文**（:36 replayBuffer）；`userMessageId`/`assistantId` 复用发起端 id，多端合并去重（:21 注释）。
3. **前端忙判定**：`currentBusy = isProcessing && busySessions[sessionId]`（InputArea.tsx:55/311）——`busySessions` 是本浏览器 zustand 计数，**跨浏览器观看端恒 false**：插话门形同虚设。
4. **插话链路**：`interject`（HiMateService:734）不校验锁归属、不广播；`injectInterjection`（AssistantRegistry.java:708）ConcurrentLinkedDeque **无条数上限**；插话气泡只走插话端本地 `addMessage`（InputArea.tsx:315）。
5. **停止**：`cancelStream`（:1188）任何端可调——后端权威 `userStopped`（StreamHub.java:49），activeStreams 过滤、join 拒绝。**语义正确，保留**。
6. **消息双轨**：localStorage + 服务端副本（`hydrateFromServer` / `mergeMessages` 按 id 合并取完整版）——刷新/换窗历史能对齐；`addMessage` 幂等守卫（2026-12-09 已加）兜底多端合并。
7. **steer**：`streamChat` 开头只 abort 本端 `abortRefs`（useSSE.ts:563-567），观看端本地无 controller → steer 天然只在 owner 端生效。

## 3. 目标模型：owner / viewer 权限矩阵

流有**唯一 owner**（发起端，clientId 标识）；owner 拥有写权限，viewer 画面一致、输入转可靠排队；刹车与拍板全员可用。

| 操作 | owner | viewer（跨浏览器） | 同浏览器多标签 |
|---|---|---|---|
| 发消息 | 直发 | 排队（发件箱，收尾自动发出） | 同 viewer（zustand 共享，视为 owner 端的分身） |
| 插话 | ✅ | ❌ NOT_OWNER，提示等待 | ✅（视为 owner） |
| steer（附件打断重发） | ✅ | ❌ 输入锁前置拦截 | ✅ |
| 停止 | ✅ | ✅（刹车是安全操作） | ✅ |
| 危险操作确认 | ✅ | ✅（拍板不挑人）+ 决议广播 | ✅ |
| 画面 | 直播 | 直播 + 插话/确认广播 | 同 viewer |

viewer 不是永久锁死：流收尾（activeStreams 条目消失）即自动解锁，排队消息自动发出。

## 4. R1 后端：身份与插话收口

（HiMateService / AssistantRegistry / SseEvent / StreamHub）

1. **clientId 走请求头 `X-Client-Id`**（不进 body/DTO）：Controller 层 `@RequestHeader(value="X-Client-Id", required=false)` 取值后作参传 service——`chatStream` 系入口把头值交给 `createHub` 记 `hub.ownerId`，`interject` 拿头值做 owner 校验；axios interceptor 全局注入一处覆盖所有 XHR 端点。`activeStreamPayloads` 透出 ownerId 供前端判断。
2. `interject` 收口：
   - `hub.ownerId` 与请求头 clientId 不一致 → `{ok:false, error:"NOT_OWNER"}`（头缺失/ownerId=null 的老前端 → 同样拒绝，提示升级）；
   - `pendingInterjections` 每会话 ≤16 条 → 超限 `TOO_MANY`；
   - EMPTY / 截断 / NO_ACTIVE_STREAM 语义不变。
3. 插话广播：成功后 `hub.send(SseEvent.interjectionAccepted(text, round))`（新事件 `interjection_accepted`），发起端与其余观看端统一渲染。
4. 每轮携带、收尾清理、叫停 drain（`drainUnconsumedInterjections`）语义不变。

## 5. R2 前端：身份与观看端输入锁

（chatStore / useSSE / InputArea / api client）

1. `clientId`（device uuid）**走请求头 `X-Client-Id`，不塞 body**：① axios 全局 interceptor 注入（一处覆盖所有 XHR 端点，新端点不漏）；② **手写 fetch 的 SSE 两处（`chat/stream` 与 `chat/stream/join`）必须手动加同一 header**——join 漏带会导致观看端拿不到 owner 判定。uuid 本体生成规则不变：惰性生成——第一次要用时检查 localStorage `himate.clientId`，没有则 `crypto.randomUUID()` 写入，此后永续复用；一处 helper 覆盖所有时机。**不绑登录、不由服务端下发**：① 登出再登录（同一浏览器）应仍是同一端，绑登录会换身份；② 服务端按账号下发会让两个浏览器同账号拿到同一 id——owner 判定按「端」不按「账号」，同端 id 即互为 owner，模型失效。丢缓存/换浏览器 = 新端 = 降级 viewer，插话被拒（NOT_OWNER，安全方向），流结束自动恢复；桌面端 WebView storage 随应用数据目录持久，正常不丢。
2. `InputArea.send` 顶部守卫：本会话在 `activeStreams`（未 stopped）**且本端非 owner**（activeStreams 条目 ownerId ≠ 本端 clientId 且 `busySessions[sessionId]===0`）：
   - 插话/steer 路径前置拦截，提示「该会话正在另一端生成中，你的消息已排队，回复结束后自动发出」；
   - 同浏览器多标签（busySessions>0）视为 owner 分身，维持现有互插能力。
3. 插话渲染切广播：`useSSE` 处理 `interjection_accepted` → `addMessage`（幂等守卫去重）；发起端本地插话的 `addMessage` 移除。
4. api client 错误分支补 `NOT_OWNER` / `TOO_MANY` 文案。

## 6. R3 前端：观看端可靠发件箱（替代 5 次即死）

1. `pendingOutbox: Record<sessionId, ChatRequest[]>`（会话级，≤5 条上限防积压）：viewer 被拦截的消息入箱并渲染「排队中」气泡。
2. 自动发出：`activeStreams` 轮询（既有 3s）见条目消失且本端无流 → 逐条 `streamChat`（串行，每条等上一条收尾）。
3. 收敛 `silentRetryAfterStop`：保留（owner 端停止余热的秒级重发场景），但它不再是 viewer 消息的唯一通道；发件箱入口在守卫处，永不再走「5 次报错丢失」路径。
4. 刷新丢失兜底：发件箱随消息双轨落 localStorage（复用 MSGS_KEY 前缀旁挂 key）。

## 7. R4 广播补齐（增强，低优先可延后）

1. **confirm 决议广播**：现有 ConfirmPanel 服务端对账轮询保留；决议发生时广播 `confirm_resolved`，各端即时收卡（轮询从 3s 降为兜底）。
2. **join 重放增强**（P3，可不做）：replayBuffer 记录事件流（cap 最近 N 条）替代纯正文——观看端后接入可见思考/工具轨迹。改动面大，单独评审后再定。

## 8. R5 测试与文档

- 后端新增/扩充 `HiMateServiceInterjectTest`：NOT_OWNER / TOO_MANY / 广播达观看端 / ownerId=null 拒绝；`HiMateServiceMultiClientTest`：viewer 发件箱不 5 次死（activeStreams 消失后发出）。跑法：`mvn test -Dtest='HiMateService*Interject*' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`。
- 前端 `npm run build` 零类型错误；双浏览器手工过 §9。
- 提交前 `bash backend/devtest.sh`；文档：README API 表补 interject 错误码与 clientId、SSE 事件表补 `interjection_accepted`；ARCHITECTURE 增「多端会话并发模型」段（本计划 §3 矩阵）。

## 9. 验证清单（双浏览器手工）

1. A 发起生成 → B 打开同会话 → B 输入被拦转排队气泡。
2. A 插话 → B 画面同步出现插话气泡（广播生效）。
3. B 直接 POST interject（带自己 clientId）→ NOT_OWNER。
4. A 连插 17 条 → 第 17 条 TOO_MANY。
5. 流结束 → B 排队消息自动发出，输入锁解除。
6. B 点停止 → 流停（刹车全员可用）；A 刷新看到 userStopped 权威态。
7. B 发生危险操作确认 → A 拍板 → 两端确认卡同步消失（R4.1）。
8. 叫停 → `interjection_undelivered` 补发链路不回归。

## 10. 风险与回滚

- 老前端无 clientId：ownerId=null → interject 拒绝（提示升级），不做放行兜底——桌面版前后端同包升级无混跑窗口；dev 属瞬态。
- 插话渲染切广播涉及多窗口合并，靠 `addMessage` 幂等守卫兜底，**重复 key 警告不得回归**（2026-12-09 事故）。
- 发件箱与 silentRetry 并存期：守卫处入口分流（viewer→箱 / owner 余热→silentRetry），路径互斥，无双重发送。
- 回滚：逐 R revert，无数据迁移；localStorage 新 key（clientId / outbox）残留无害。
