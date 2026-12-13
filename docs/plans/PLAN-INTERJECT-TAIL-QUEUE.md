# PLAN-INTERJECT-TAIL-QUEUE — 收尾期插话降级排队（第二轮：终态前标记 + 文案诚实化）

> 2026-12-16 · 起因：长任务收尾阶段立马发消息，气泡显示「插话未送达」，师兄预期是**排队**。
> 第一轮修复（2026-12-15，随 0.2.87/0.2.88 发版）只关了 detach→release 窗口（closing 标记），
> 本轮补齐 done 之前的窗口并让显示语义诚实。

## 1. 症状与根因

用户视角：长任务接近尾声发消息 → 气泡「已插话」→ 稍后变「插话未送达」→ 800ms 后自动转正式消息重发。
消息没丢，但展示成"失败"，且受理口径与用户预期（排队）不符。

两个竞态窗口（按时间序）：

- **窗口①（长窗口，最终作答轮）**：模型进入最后一轮（写总结、无下一轮），流仍活跃、closing 未置位。
  插话被受理 ok → 永远没有下一轮携带 → 收尾 drain 摘出 → `interjection_undelivered` → 气泡「未送达」。
  后端在受理时**无法预知这是最终轮**（token 还在流），此窗口只能靠收尾转正，无法根除。
- **窗口②（短窗口，done→detach）**：`hub.send(done)` 在前、detach 回调 `rtEntry.markClosing()` 在后。
  done 已发、前端已收（busy 已清），用户手快发消息 → 前端若 activeStreams 轮询未刷新（3s 周期）仍判
  ownerBusy → 走插话 → 后端 closing 未置位 → 受理 ok → 必然 undelivered。**本窗口可根除。**

## 2. 修复方案

### 2.1 后端：markClosing 前移到终态事件发送之前（关窗口②）

语义从「done 已发出、detach 与放锁之间」提前为「终态即将发出」。done/error 一发，interject 立即
NO_ACTIVE_STREAM → 前端落回普通发送 → 撞锁 SESSION_BUSY → 自动排队，正是师兄要的语义。

改动点（HiMateService.java）：

1. `streamToken` 的 `onCompleteResponse`（≈L2213）：`hub.send(done)` **之前**置 `rtEntry.markClosing()`
2. `onError`（≈L2218）：终态 error 事件发送前同样置位
3. 流启动失败路径（≈L2313）：done 前置位
4. 媒体回合（≈L1395）：`emitter.send(done)` 前 `rtMedia.markClosing()`
5. detach 回调里的 markClosing **保留**（volatile 幂等，防御式）

### 2.2 前端：「插话未送达」文案改排队语义（诚实化窗口①）

窗口①受理时不知是最终轮，无法根除——但补发链路实际就是「排队自动发出」。改文案让显示诚实：

- `MessageItem.tsx`（≈L303-308）：`interjectionUndelivered` 徽标文案
  `插话未送达` → `本轮已结束 · 自动排队发出`；tooltip 同步
- 机制不动：`interjection_undelivered` 事件 → markUndelivered → 800ms 补发 → busy 则撞锁排队，
  链路本身是消息不丢的安全网

## 3. 边界与已知影响

- **BUDGET_EXHAUSTED 续跑场景**：error 发出后（keepInterjections 保留队列给续跑），窗口内新插话从
  「受理进队列、续跑注入」变为「NO_ACTIVE_STREAM → 排队、release 后作为正式消息发出」。语义等价偏移，
  模型仍能看到，且更符合「收尾期消息=排队」预期。自动续跑（autoResume）的「继续」不插队不受影响。
- markClosing 提前透出 closing:true：前端 ownerBusy 判定（InputArea 已排除 closing 条目）更早生效，
  双保险（拒绝 + 不路由进插话）。
- 误伤面：无。onCompleteResponse/onError/媒体 done 均为真终态，之后绝无下一轮。

## 4. 验证

1. 后端定向单测：`HiMateServiceRuntimeStateTest`（已有收尾期 NO_ACTIVE_STREAM 用例）
   - 新增断言：终态事件发送前 closing 已置位（可经媒体回合路径测，同步可测；流式路径靠 detach 幂等既有测试兜住）
   - 命令：`cd backend && mvn test -Dtest='HiMateServiceRuntimeStateTest' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`
2. 前端：`cd frontend && npm run build`
3. 人工验收：长任务收尾期发消息 → 气泡应为普通消息（排队），不再出现「插话未送达」；
   最终作答轮插话 → 显示「本轮已结束 · 自动排队发出」→ 自动重发

## 5. 改动清单

| 文件 | 改动 |
|---|---|
| backend/.../service/HiMateService.java | onCompleteResponse/onError/流启动失败/媒体回合 done 前置 markClosing；detach 保留幂等 |
| frontend/src/components/Chat/MessageItem.tsx | interjectionUndelivered 文案 + tooltip 改排队语义 |
| backend/.../HiMateServiceRuntimeStateTest.java | 新增终态前置置位断言 |

不动的：interject 准入逻辑、drain/undelivered 事件、前端补发链路、markInterjectionsStuck 兜底。
