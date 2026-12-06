# HiMate 会话链路对抗性审查报告（2026-12-06）

> 本报告补写自 2026-12-06 会话链路对抗性审查（三路并行：后端对话循环 / 持久化与工具审批 / 前端会话状态机），产出 30+ 条发现。修复计划见 [docs/plans/2026-12-06-PLAN-SESSION-REVIEW.md](../plans/2026-12-06-PLAN-SESSION-REVIEW.md)，与 [PLAN-LONG-TASK](../plans/2026-12-06-PLAN-LONG-TASK.md) 合并执行完毕。审查起因是「停止按钮」语义的三轮迭代（0.2.12–0.2.14 已修 spinner / 自动接入 / 刷新持久化三道洞，提交 00196f4 / 2be9387 / e3530af）。

## 一、审查范围与方法

- **范围**：后端对话循环（HiMateService / StreamHub / StreamFinale / AgentTurnStore / AutoCompactingChatMemory / ShellConfirmService / AgentTurnReconciler）、持久化层（FileChatMemoryStore / SessionMessageStore / MemoryCheckpointStore）、前端会话状态机（useSSE / chatStore / InputArea / MessageItem）。
- **方法**：三路对抗性审查，假设每条链路以最坏方式失败——超时、并发、重连、双窗口、快速重启——逐条构造故障路径并人工核实代码可达性。
- **处置**：P1 + P2 全部修复（C1→39c2a9a、C2→17874db、C3→1caa751、C4/C5→aa30079）；窄竞态与成本大于收益项记录在案不修（第三节）。

## 二、重点问题与修复

### P1-A｜SSE 5 分钟超时 = 放锁的幽灵流（架构根源）

`HiMateController` emitter 绝对超时 5 分钟 → `abortStream` 执行**完整** finisher（completeAll / 摘 hub / notifiers / **unlockSession** / 回合标 COMPLETED），但底层 TokenStream 无任何取消机制、继续生成：

1. 新请求拿到已放的锁 → 新旧两个 agent 循环并发写同一 `AutoCompactingChatMemory`：交错序列触发「messages 参数非法」或孤儿工具结果被静默丢弃；
2. 被弃流的确认通知器是会话键的，旧回合的危险命令确认卡推到新回合窗口，用户在新上下文里批准旧命令；
3. 超时把仍在生成的回合写死 COMPLETED（真实 FAILED / 截断丢失）；`AgentRoundTracker` 无归属校验，旧流迟到 bump 污染新回合的轮次与 `agent_turns.rounds`。

**修复（C2，17874db）**：收尾器拆 `detach()` / `release()` 两段——自然结束走 detach+release；SSE 超时**只 detach 不放锁**，锁与回合留给幽灵流自然收尾；30 分钟看门狗兜底强制释放。`AgentRoundTracker` register 绑定 turnId、bump 校验归属；`updateRounds` 加状态守卫。后续 011a107 进一步把幽灵期的轮次追踪 / 观看窗口 / 确认通知 / 任务供给全部保活（StreamFinale abort 轻量化）。

### P1-B｜`.env` 敏感判定缺忽略大小写

`FileTools.SENSITIVE` 第 80 条 `^\.env($|\..*$)` 是 9 条中唯一没有 `CASE_INSENSITIVE` 的——写 `.ENV` / `.Env.local` 零确认零提示（Windows 文件系统大小写不敏感，实际命中的就是 `.env`）。

**修复（C1，39c2a9a）**：补 `CASE_INSENSITIVE`；`isSensitive` 同时检查原名与去尾随空格/点的变体（防 `evil.bat ` 新建绕过）；grep 跳过符号链接文件；`ShellTools` disabled/off 路径补 history 留痕；`ensureSession` 校验 `SAFE_ID`。

### P1-C｜前端排队重发无视叫停 + 观看态发送走错分支

- 90s 排队轮询（useSSE.ts）到点无条件重发，不看叫停记录；等待期间点停止拦不住；
- 观看态 `currentBusy=false`（watchSession 不 setProcessing）→ 纯文本发送跳过插话分支走 steer → `cancelSessionStream` 的 `completeAll` 砍断发起窗口订阅；
- `dismissedStreams` 曾是内存态（已修：e3530af 持久化）。

**修复（C4/C5，aa30079）**：排队重发前查 dismissedStreams（后由 7489f6c 改进为按时间戳判断，历史叫停不再误杀）；`currentBusy` 纳入观看态；`abort()` 移除全量 abort 兜底；插话失败仅 `NO_ACTIVE_STREAM` 回落普通发送；`mergeMessages` 对 `toolCalls/fileUrl/type/error/errorCode/errorDetail/roundStats` 做空侧补非空侧；`tool_result` 按「最新同名 running 调用」兜底配对；`dismissStream` 改记服务端 startedAt（LAN 时钟偏差免疫）。

### 其余已修复（C1/C3 批次）

interject TOCTOU 泄漏（streamToken 开工即 clearInterjections）；StreamHub.join 重放与订阅之间的丢 token / 乱序窗口（订阅进 bufferLock + per-subscriber 待发队列）；finisher 先 `streamHubs.remove` 再 `completeAll`（消除 join 死 hub 窗口）；`stream.start()` 包 try-catch；deleteSession 感知进行中的流（锁被占或 hub 存在抛「会话正在生成中」）；`putSessionMessages` 校验会话行存在；`FileChatMemoryStore` tmp 文件名加随机后缀；`AgentTurnReconciler` 宽限改为进程构造时刻之前才算遗留（修 <30s 快速重启僵尸行）；`ShellConfirmService.await` 超时分支重查 approved、`settle` 对已 expired 返回 false、`settleApproval` 返回 boolean、`markRunning` 验 confirmId 归属。

## 三、记录在案不修

| 项 | 原因 |
|---|---|
| 真·硬中断生成 | langchain4j 1.18 TokenStream 不暴露取消句柄；HTTP 层掐断需动模型客户端，独立工程 |
| 迟加入观看端缺工具事件 | StreamHub 只重放文本；完整方案=事件重放缓冲，成本大于收益 |
| SessionMessageStore 双窗口 last-writer-wins | 设计声明接受（幂等覆盖） |
| FileChatMemoryStore 写失败静默 | cache 掩盖 + 重启回滚；完整方案=写前日志，暂记 |
| .corrupt 隔离后原文不可回窗 | 有归档与展示层兜底 |
| 记忆 IO 放大（每 add 全量重写） | 性能项，桌面单会话规模可接受 |
| doCompact keepFrom 陈旧索引 / hardTrim checkpoint PK 撞号 | 窄竞态（依赖幽灵流场景，C2 消除根源后不可达） |
| 同步 demo 路径无确认卡 | demo 链路，声明过 |
| sessionLocks 常驻条目 | 有界（会话数） |
| watchRetries 计数重置 / beacon 64KB | 边角 |
| interject / activeStreams 越权面 | LocalOnlyFilter 本机约束已覆盖 |
| 压缩同步阻塞 120s | C2 消除幽灵流后仅表现为回合变长 |

## 四、验证

- 后端全量 `mvn test -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target` 绿（571/571，含 C2/C3 新增单测：ShellConfirmService 竞态语义 / AgentTurnStore 守卫 / Reconciler cutoff / StreamHub join 队列）
- 前端 `npm run build` 绿
- 部署冒烟项：5 分钟长回合超时后立即重发不再串台；停止后排队消息不再自动发出；观看窗口插话生效；写 `.ENV` 弹确认；删除生成中会话被拒绝

## 五、提交切分（实际落地）

C1 `39c2a9a` 安全确认面加固 → C2 `17874db` detach/release 分离 → C3 `1caa751` 流生命周期一致性 → C4/C5 `aa30079` 前端合并批（与 PLAN-LONG-TASK 合并执行，交叠点按统一设计落地）。
