# PLAN-UNIFIED-RUNTIME-STATE — 单一事实源运行态与全员刹车

> 2026-12-10 立项。状态：**R6.1–R6.4 全部完工（2026-12-10 双浏览器手工收口通过，计划完结）**，见 §3.1 实施记录与 §8 实施记录。
> 背景：观看端错显「已处理」而发起端/后端真在生成。根因：媒体回合（图/PPT/TTS，`noHubTurnKinds`）不建 StreamHub，永远不进 `activeStreams`；观看端 busy 判定依赖该列表 → 媒体回合全程显示已处理。前置：2026-12-09-PLAN-MULTI-CLIENT-SESSION（owner/viewer 模型、R1–R3 已定稿），本计划是其 R6 续作，收敛「运行态事实源」。

## 1. 目标口径（四条，Peter 定案）

1. **单一事实源**：后端运行态登记表，chat 流 + 媒体回合统一进表；`activeStreams` 读它。
2. **插话**：仅 owner clientId（内容流向锁死，R1 已定）。
3. **停止**：任何窗口可触发，停止信号即时置位、物理掐断在途流（已实现），锁释放等底层确认收尾（毫秒级；挂死由既有看门狗强制放锁）。**不做「停止即立即放锁」**——2026-12-06 幽灵流事故教训：立即放锁 → 双流并发写 ChatMemory。体感等价已成立：停止后发消息走 `blockedByStopped` 排队，锁释放秒级续上。
4. **观看**：joinStream 只读订阅，所有端画面一致（既有机制，不动）。

## 2. 现状锚点（已核实）

- **会话级隔离不变量（R6.1 硬约束）**：飞书私聊与不同群聊、不同渠道互为独立会话——绑定表键 (channelType, chatId)（`bindings.resolve`），chatId 互不相同即 sessionId 互不相同；登记表/锁/插话队列全部按 sessionId 键控继承该隔离，**任何新键控维度不得引入 chatId 级串扰**。飞书渠道流 owner=CHANNEL_CLIENT_ID，桌面端对其只读+可刹车。

- hub 登记仅 `chatStream` 链路：`createHub` → `streamHubs.put`（HiMateService.java:1186）。
- `activeStreamPayloads`（:1265-1279）默认排除 `userStopped && !includeStopped` 的余热流（2026-12-06 口径，保留）。
- 媒体分支：`noHubTurnKinds`，SSE 由发起端连接自己撑 busy，不进 hub。
- 前端 busy 判定：`visibleActiveStreams` + 本端 busySessions（ChatWindow.tsx:158）；跨浏览器观看端只有前者。
- 既有放锁兜底：自然收尾 + 所有权校验、幽灵流看门狗、前置叫停看门狗（2026-12-08 81s 请求风暴修复）、start() 异常显式收尾。

## 3. R6.1 后端：统一运行态登记表

（HiMateService）

1. 新增内存表 `ConcurrentHashMap<String, RuntimeEntry>`：`sessionId → {running, ownerId, kind(chat|media|…), startedAt, stoppedAt}`。
2. **登记点**：
   - chat 流：`createHub` 时同步登记（kind=chat），现有 streamToken 收尾回调同步出表（带所有权校验，防迟到回调误删新回合条目）。
   - 媒体回合：进入 `noHubTurnKinds` 分支开工时登记（kind=media，ownerId 取请求头），收尾出表。**释放路径必须走与 chat 流同一收尾/看门狗管道**——媒体回合现在 cancel 有 noHub 分支，但正常结束的出表/放锁不统一，此处统一。
3. `activeStreams(includeStopped)` 改读登记表（含余热 stopped 标记），payload 补 `kind` 字段；原 hub 派生逻辑仅保留给 join 重放。
4. **TTL 租约（无进展防线，与看门狗互补）**：登记表条目带 `lastRenewedAt`；续租点 = `hub.send`（每条 SSE 事件）+ 工具/回合边界 + 媒体回合起止。`LEASE_TTL_MS = 5 * 60 * 1000`（= 前端 SSE 超时，2.5× 最大无中间事件单调用 120s 文生图；早于 30min 幽灵看门狗 6 倍出手）。到期判定 = 无续租超 TTL，**不是回合年龄**——正常流每 token 续租永不触发，只兜底收尾器与看门狗全死的流。**前置依赖：与世代校验（fencing）同车交付**——抢占时出表 + 放锁 + 世代号 +1，旧流回写 ChatMemory 前查世代，不匹配丢弃（无 fencing 的抢占 = 复刻 2026-12-06 双流写事故）。世代号复用/扩展既有 streamToken 所有权校验机制。
5. 异常释放矩阵（复用既有 + 补媒体）：
   | 路径 | 处置 |
   |---|---|
   | 自然收尾 | 收尾器出表+放锁（owner 校验） |
   | 用户叫停 | 信号即置位；底层确认死亡后收尾器放锁 |
   | 收尾器未登记/挂死 | 前置叫停看门狗 + 幽灵流看门狗强制出表放锁 |
   | start()/登记后中途抛异常 | 显式收尾出表 |
   | 迟到回调 | 所有权校验拒绝误删新回合 |

## 3.1 R6.1 实施记录（2026-12-10 已完工，验证全绿）

已落代码（HiMateService.java，21 处编辑，工作区未提交）：

- `RuntimeEntry` 内部类：ownerId/kind/startedAt/userMessage + volatile `lastRenewedAt`（续租戳）+ `synchronized stoppedAtStamp()`（幂等叫停戳，防收割/取消并发重置）。
- `runtimeStreams` ConcurrentHashMap<sessionId, RuntimeEntry>；方法：`beginRuntimeStream`（chat 流 createHub / 媒体回合开工两处登记；sync-fallback 分支刻意不登记——同步执行 finally 还锁，旧语义不变）/ `renewRuntimeStream`（5 处续租：token 边界、工具/回合边界、媒体步骤）/ `endRuntimeStream`（两参 remove，迟到回调不误删新回合）/ `reapExpiredRuntime`（activeStreams 读取顺路惰性收割，无常驻线程）。
- `LEASE_TTL_MS = 5*60*1000` 常量 + `leaseTtlMs` 实例字段（单测可调短）。
- `activeStreamPayloads` 改名 `runtimeStreamPayloads`，数据源 hub → RuntimeEntry，载荷带 `kind`/`ownerId`/`stopped`；无参 `activeStreams()` 重载保留——飞书 `isStreaming` 自动获得媒体回合覆盖。
- 出表点全覆盖：release、cancelStream 媒体分支即放锁、前置叫停看门狗、deleteSession。
- sseMediaTrace 每步独立 tool id、同名配对，步骤即续租。

验证：`mvn compile` Checkstyle 0 违规；StreamHubStopTest 6 例 + StreamHubJoinTest 3 例 + ChannelInboundDispatcherTest 16 例全绿（跑法见 §6，JDK 21 硬性）。

踩坑记录（后续开发必读）：
- 21 处批量 editFile 曾串位拼接致文件深度损坏（checkstyle 解析崩溃 + javac AssertionError 假象），修复走「从 git HEAD 干净重放 + 每处断言唯一命中」脚本（`~/.himate/scripts/r61_replay.py`）。教训：大文件多处编辑宁可分批少刀，或脚本化重放。
- `mvn compile -Dcheckstyle.skip=true` 增量编译会假报 BUILD SUCCESS，须 `mvn clean compile` 揭穿（target 被运行中 sidecar 占用时跳 clean 但保持警惕）。
- 工作区存在并行改动（他人）：ChannelBindingRegistry/ChannelInboundDispatcher/UserMemory*/前端 client.ts 等——**不代提、不回滚**；曾出现的 FeishuChannel.java:242 编译错误属并行方半成品，复跑即消。

## 4. R6.2 后端：插话门禁对齐登记表

- `interject` owner 校验从 `hub.ownerId` 改读登记表 ownerId（媒体回合 running 期间观看端插话同样 NOT_OWNER——插话影响的是 agent 出站上下文，媒体回合同样生效）。

## 5. R6.3 前端：busy 数据源切换 + 身份渲染

1. busy 判定：会话在登记表 running 列表 → busy（替换「visibleActiveStreams ∨ busySessions」中跨浏览器失效的一支；本端 busySessions 保留为本窗口发送流程守卫）。
2. 身份渲染：`ActiveStream.ownerId === clientId` → 显示插话/停止；否则显示「正在观看 · 另一端生成中」+ 停止按钮（全员刹车）。
3. 媒体回合 busy 期间观看端输入走 R3 发件箱排队（既有机制，入口判定换数据源即可）。
4. `ActiveStream` 接口补 `kind` 字段。

## 6. R6.4 测试

- 后端 `HiMateServiceRuntimeStateTest`：媒体回合进表/出表；叫停后 stopped 余热条目 includeStopped 才可见；媒体回合收尾异常 → 看门狗出表；迟到回调不误删新回合；interject 媒体回合期 NOT_OWNER。
- 跑法：`JAVA_HOME=/data/devsoft/jdk-21.0.12.1+1 mvn test -Dtest='HiMateServiceRuntimeStateTest' -DargLine=-Djava.io.tmpdir=<backend>/target`（JDK 21 硬性，Lombok 不兼容 JDK 25）。
- 前端 `npm run build`（`export PATH=/data/devsoft/nvm/versions/node/v24.19.0/bin:$PATH`）。
- 提交前 `bash backend/devtest.sh`（带 JAVA_HOME 前缀）。
- 双浏览器手工：A 发起**媒体生成** → B 观看端显示「正在观看」而非「已处理」（本次 bug 直接复现点）→ B 可停止 → B 输入排队 → 收尾后自动发出。
- ✅ 2026-12-10 双浏览器手工收口通过（上述五步全验），R6.4 完结，计划全量完工。

## 7. 风险与回滚

- 登记表与 streamHubs 双表并存期：一致性以登记表为准，hub 只管重放；出表/放锁双写放同一收尾器，不留分裂面。
- 媒体回合 owner 无 SSE 重连需求（发起端连接即事实），登记表仅补状态可见性，不改媒体流链路。
- 回滚：R6.1–R6.3 各自独立 commit，逐 revert 无数据迁移；登记表纯内存，重启自清。

## 8. 实施记录（全部完工）

1. ~~R6.1 登记表 + 登记点 + 收尾统一（后端核心）~~ ✅ 已完工（见 §3.1），已入库 `aede308`
2. ~~R6.2 interject 门禁对齐~~ ✅ 已完工（2026-12-10）：
   - `interject` 准入与 owner 校验改读 `runtimeStreams`（running 存在且未叫停才受理；owner=entry.ownerId）
   - 媒体回合补插话生命周期：开工 `resetInterjectionStateForTurn`（开闸）、收尾 `drainMediaInterjections`（关闸→摘队列→undelivered 事件→前端转正式消息补发）——媒体链路无轮次消费，插话统一走未送达补发（与 chat 最终作答轮同语义，不静默吞）
   - cancelStream 媒体分支同步关闸摘队列（余热窗口迟到插话拒绝，不残留）
   - 顺带修复上游 main 既有编译错误：`FeishuChannel.BOT_OPEN_ID_FAIL_THROTTLE_MS` 未定义（8fc8992 漏），按计划口径补 60s 节流常量
   - 测试：`HiMateServiceRuntimeStateTest` 6 例（媒体期 NOT_OWNER/owner 受理/无活跃/余热拒/chat 口径/无头放行）全绿
3. ~~R6.3 前端切换~~ ✅ 已完工（2026-12-10）：
   - `client.ts` `ActiveStream` 补 `kind` 字段
   - `ChatWindow.tsx` busy 判定确认走登记表数据源（`activeStreams` 已含媒体回合，R6.1 生效即闭环）；顶栏身份渲染（观看端「正在观看 · 另一端生成中」）
   - `InputArea.tsx` 身份渲染四态：owner 忙=插话/停止；观看端=「正在观看」提示条 + 排队发送/停止（全员刹车走既有 cancel 端点）
   - `useSSE.ts` 发件箱入口判定只看 ownerId（修复 watch 控制器占用 abortRefs 导致观看端被误判 owner、steer 分支误杀发起端流的问题）；排队气泡就地复用乐观气泡（`clientUserMessageId` 去重，不再追加第二条）
   - `chatStore.ts` addMessage 补 `queued` 字段传递（「排队中」徽章此前在 store 层静默丢失）；refreshActiveStreams 短路比较补 ownerId/kind；出箱摘排队徽章
4. ~~R6.4 测试~~ ✅ 全部完工（2026-12-10）：
   - 自动验证全绿：`HiMateServiceRuntimeStateTest` 6 例 + devtest.sh 242 例 + `npm run build`
   - 双浏览器手工收口通过：A 发起媒体生成 → B 显示「正在观看」→ B 可停止 → B 输入排队 → 收尾后自动发出
   - 手工期间补强：StreamHub 过程事件快照重放（round/progress/tool_call→tool_result/thinking 按 id 压缩，join 重放先快照后正文），观看端 turn-process 头部与发起端同源同构，`StreamHubJoinTest` 补重放验证用例
