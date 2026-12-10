# PLAN-UNIFIED-RUNTIME-STATE — 单一事实源运行态与全员刹车

> 2026-12-10 立项。状态：规划定稿，待实施。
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

## 7. 风险与回滚

- 登记表与 streamHubs 双表并存期：一致性以登记表为准，hub 只管重放；出表/放锁双写放同一收尾器，不留分裂面。
- 媒体回合 owner 无 SSE 重连需求（发起端连接即事实），登记表仅补状态可见性，不改媒体流链路。
- 回滚：R6.1–R6.3 各自独立 commit，逐 revert 无数据迁移；登记表纯内存，重启自清。

## 8. 实施顺序

1. R6.1 登记表 + 登记点 + 收尾统一（后端核心，先做）
2. R6.2 interject 门禁对齐（小）
3. R6.3 前端切换（媒体回合 bug 验证点在此闭环）
4. R6.4 测试 + 手工验证清单
