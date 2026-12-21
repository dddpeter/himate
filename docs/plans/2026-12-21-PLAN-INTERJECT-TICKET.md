# PLAN-INTERJECT-TICKET：生成中插话票据制改造

## 背景与问题

现行插话对账按「文本匹配」（`texts.includes(m.content)` / `m.content === text` / `m.interjectionId` 缺失）：
同文本多条插话无法区分——`interjection_undelivered` 事件会把两条同文本插话一起标未送达、
补发摘气泡时误摘另一条、观看端幂等去重误判重复。参照 hermes-agent steer 机制
（`_steer_fates` 按 ticket 结算、`withdraw_steer(ticket)` 按票据退回），改为**票据制**：
插话受理即生成唯一 id，贯穿「受理 → 消费（consumed）→ 未送达（undelivered）→ 补发摘气泡」全链路。

三层判定口径不变：后端收尾摘队列（权威）+ `interjection_undelivered` 事件（实时）+ done 后 5s 自愈（兜底）。

## 需求清单（R 编号）

- R1 票据生成与下发：`interject` 受理生成 `ticketId`（`AssistantRegistry.newTicketId()`），
  随 HTTP 返回（`InterjectResult.id`）与 `interjected` 事件（载荷 `{id,round,text}`）下发。
- R2 未送达事件带票据：`interjection_undelivered` 载荷由 `{texts:[...]}` 改 `{items:[{id,text},...]}`；
  旧载荷格式前端兼容（id 缺省退回文本匹配）。
- R3 前端按票据对账：气泡携带 `interjectionId`；consumed / undelivered / 补发摘气泡一律按 id 对账；
  无票据（旧后端消息、自愈路径无 id）退回文本匹配。
- R4 幂等去重按票据：本地乐观气泡 vs `interjected` 广播回环，同票据不重复上屏；无票据退同文本判定。
- R5 5s 自愈路径适配：`markInterjectionsStuck` 派发的 CustomEvent 载荷由 `texts` 改 `items`
  （气泡内存态无服务端票据 id，带 `text` 走文本匹配兜底），与 InputArea 新解构对齐。
- R6 store 字段透传闭环：`interjectionId` 进 `addMessage` 字面量 + 合并 patch 两处
  （本仓库铁律：不进字面量/合并逻辑就在 store 层静默丢失——「已插话」「排队中」徽章两次前科）。

## 不改的东西

- 闸门 API（open/close/remove）语义与调用时序不动；
- `AssistantRegistry` 双 `injectInterjection` 重载（无 id 旧签名保留，生成票据兜底）；
- 飞书渠道观察端只按文本行去重「已插话」标记行，不吃票据，不动；
- 队列持久化（hermes 式 admission 台账）本轮不做，明确排除。

## 已完成（压缩前）

后端：`InterjectionEntry` 加 `id`、`UndeliveredInterjection(id,text)` record、双重载
`injectInterjection` + `newTicketId()`、`drainUnconsumedInterjections` 返回 `List<UndeliveredInterjection>`；
`SseEvent.interjected(id,round,text)` / `interjectionUndelivered(items)`；`HiMateService.interject`
生成票据、返回 `id`、广播带 id——**后端已编译通过（Checkstyle 过，LineLength 修过一次）**。

前端已改：`Message.interjectionId` / `InterjectionTicket` 类型、`SsePayload.items`、
`InterjectResult.id`；chatStore `lastInterjection+ticketId`、`addInterjectedMessage`/`markInterjected`
带票据、`markInterjectionsUndelivered(items)`/`dropInterjected(text,ticketId?)` 按 id 对账、
`addMessage` 字面量补 `interjectionId`（R6 一半）；useSSE 两事件票据适配（R2 前端半）；InputArea
undeliveredHandler 按 `items` 补发（R3 一半）、send 插话路径票据写入 + 幂等按票据（R4）；
**tsc 通过**（SsePayload.items 类型补后 rc=0）。

## 剩余步骤

1. **R5 自愈路径**：chatStore `markInterjectionsStuck` 派发载荷 `texts` → `items`（`{text}` 无 id），
   与 InputArea `items` 解构对齐——当前断点：自愈事件 InputArea 收不到。
2. **R6 收尾**：chatStore 合并逻辑两处（patch 分支 + 对象字面量，~533/~559 行区）补 `interjectionId`。
3. **MessageItem.tsx**：查 `interjectionId` 是否需要透传（展示只看 interjected*/consumed/undelivered
   布尔位，预计不动；git status 显示该文件已有改动，先 `git diff` 确认归属再决定是否提交）。
4. **后端单测**：`AssistantRegistryTest` 适配（票据注入/未消费 drain 带 id/幂等）；跑
   `mvn test -Dtest='AssistantRegistryTest,HiMateServiceInterjectTest'`（带 `-DargLine` tmpdir + JDK21）。
5. **前端验证**：`npx tsc -b --noEmit` 复跑；`npm run build` 收尾跑一次。
6. **提交**：按主题拆（后端票据 / 前端对账 / persist 修复如仍在 diff），中文 conventional commits；
   工作区他人改动（TurnProcess.*、MessageItem 若非本任务）不代提。

## 验证口径

- 后端编译 0 违规；定向单测绿（票据 drain 幂等、未消费带 id、同文本两条各归各票据）。
- tsc 0 错误；build 通过。
- 逻辑自证点：同文本两条插话 A/B——A 未消费 → undelivered 只标 A 的气泡；补发摘气泡只摘 A，
  B 的徽章不受影响（对照旧逻辑 texts.includes 双双误伤）。
