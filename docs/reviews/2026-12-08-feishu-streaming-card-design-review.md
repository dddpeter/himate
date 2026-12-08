# 设计评审：飞书流式卡片（PLAN-FEISHU-STREAMING-CARD）

> 2026-12-08 自评审（对抗式走查，吸收 picoclaw 自家 bug 评审的评审基准）。对象：`docs/plans/2026-12-08-PLAN-FEISHU-STREAMING-CARD.md` 初稿。
> 逐项核查依据：HiMateService.java（chatStream/doChatStream/streamToken/cancelStream 全文）、StreamHub.java、StreamFinale.java、ChannelInboundDispatcher.java、picoclaw feishu_stream.go/feishu_stream_card.go、Spring 6.2.1 SseEmitter 字节码。

## 结论

初稿有 3 个 P0（不修则功能错误/卡片永久转圈）、5 个 P1（不修则有行为回归或不可测）。全部已回写进 plan（见「修订」标记）。评审后判定：**架构方向成立，修订后可执行**。

## P0（功能错误级）

### P0-1：chatStream 异步路径立即返回，dispatch 不能原地收尾
`chatStream` 的流式接管路径（doChatStream 返回 true）在 `stream.start()` 后立即返回，TokenStream 在 langchain4j 回调线程继续跑。初稿让 dispatch 在 `chatStreamObserved` 返回后照旧走 finally 删 Typing + 推游标——** Typing 会在生成开始 1 秒内被删、游标在回合结束前被推进**（流式中途 JVM 退出 → 消息已标处理但用户没收到，补投递也不会重投）。

**修订**：流式路径的收尾动作（游标推进）全部挪进 streamer：onDone 由 dispatcher 构造时注入（闭包捕获 msg），由 streamer 的单线程 executor 在封卡任务完成后调用；dispatch 对流式路径「发完即返回」，不设 finally 清理。同步路径保持现状（chat() 阻塞到终态 → sendReply → advanceCursor）。

### P0-2：终态通知路径清单不完备 → 卡片永久转圈
逐条走查 chatStream/doChatStream/streamToken 的所有 return 点，初稿漏了 4 处：
1. **chatStream busy 分支的「join 成功」子分支**（本地 UI 正在生成、渠道消息进来 → tryLock 失败 → join 观看成功静默返回）：初稿只挂了 join 失败分支。后果：卡片已建但永不收口（B1 幽灵卡同款）。两处子分支都要 onFinal(SESSION_BUSY)。
2. **doChatStream 兜底 catch**（L785-797：异常 → SSE error + completeWithError）：需 onFinal(UPSTREAM_FAIL)。
3. **streamToken start() 失败 catch**（L1413-1425）：需 onFinal(INTERNAL)。
4. **resumeInterruptedTurn 两处校验失败**（渠道侧 resumeTurnId 恒 null 不可达，防御性挂上）。

**修订**：plan §3.3 挂点表补全；并新增「终态路径核对清单」（评审 §4）作为批次 A 验收项——每条 return 路径必须有对应 onFinal 或显式注明不可达。

### P0-3：空卡 + 忙/停止场景的兜底文案与「谁发忙回复」未定义
SESSION_BUSY（本地占锁）与 USER_STOPPED 空内容时：删卡后飞书用户没有任何文字回复，本地 UI 用户看到卡片凭空消失。初稿只写了「空卡删除」。

**修订**：streamer.onFinal 无内容（无正文/无思考/无工具/无确认行）时：删卡消息 + 按 errorCode 发兜底文本（SESSION_BUSY → 忙文案；USER_STOPPED → 静默不回（「停止」命令已有独立回执）；其余错误 → 错误文案）；有内容 → 正常封卡不加兜底文本。

## P1（行为回归/可测性级）

### P1-1：DiscardingSseEmitter 覆写清单不全
Spring 6.2.1 的 `send(Set<DataWithMediaType>)` 是包私有（无法覆写），但 hub 广播与 SseEvent 都走 **public `send(SseEventBuilder)`**，加上 `send(Object)`、`send(Object, MediaType)`、`complete()`、`completeWithError(Throwable)` 全部覆写为空实现即可完整吸收（SseEmitter 的 earlySendAttempts 缓存被绕过，零内存驻留）。

### P1-2：缺 CardApis 测试缝
Client.Builder 不支持 baseUrl 注入（已验证），HTTP 层单测不可行。按 picoclaw 的 fake-function 模式：CardKit 调用收敛到包可见接口 `FeishuCardApi`（createCard/sendCard/updateCard/elementContent/settings/deleteMessage），streamer 只依赖接口；生产实现包 FeishuChannel 的 SDK 调用，单测注入 fake 断言调用序列（创建→元素写×N→封卡→settings）。补进批次 B/C。

### P1-3：Typing 反应时序
建卡成功后卡片本身就是进度指示，Typing 表情应**建卡成功即删**（而非等封卡）；onDone 只负责游标推进。同步路径不变。

### P1-4：观察者缺段落分隔等价物
hub 的 `ensureParagraphBreak()`（工具边界补空行）不经 broadcastText，观察者的 onToken 钩子收不到分隔符。在 beforeToolExecution 通知点同时给 observer `onBeforeTool()`——内部条件补 `\n\n`（复刻 hub 判定：全文非空且不以换行结尾才补，避免双空行）。正文与卡片视觉一致。

### P1-5：刷新卡 answer 快照预算
初稿写了 24KB（封卡口径）。按 picoclaw：刷新卡快照 clamp 12KB（纯显示层，元素打字机仍收全文），封卡 24KB。已区分。

## P2（记录在案）

- FeishuSettings.save() 也走 normalize（前端 POST 不带 streaming 字段时回写 null 防呆）。
- 媒体生成路径 fileUrl 拼进收尾文本为 markdown 链接（127.0.0.1 地址外网不可达，注明限制；飞书图片消息直发留二期）。
- 幽灵流（abortStream）仅本地 SSE 路径存在，渠道回合无 SSE 超时，观察者不受影响——写入 plan 已知限制。
- WATCHDOG：cancelStream 路径观察者在 detach 前已封卡，宽限期看门狗触发时 onFinal 幂等空转，无需挂点（已验证 StreamFinale）。

## 不可变式（移植自 picoclaw，批次执行红线）

1. 卡片失败绝不失败 LLM 回合——所有 CardKit 调用异常吞掉记日志；onFinal 永不抛。
2. 封卡必达三兜底：final 卡 → minimal 卡 → sendText 全文。
3. 全卡更新必带 streaming_config；streamingLost 后 config 换 update_multi。
4. seq 单调递增且发送序==分配序（单线程 executor FIFO）。
5. 网络调用只在 streamer executor 线程（绝不占 TokenStream 回调线程/WS 回调线程/dispatch 池）。
6. onFinal 全局恰好一次（notifyObserverFinal 幂等 + streamer done 双守卫）。
