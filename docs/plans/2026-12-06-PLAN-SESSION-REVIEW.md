# PLAN-SESSION-REVIEW — 会话链路对抗性审查与修复计划

- 日期：2026-12-06
- 状态：**执行中**——2026-12-06 用户授权并入 [2026-12-06-PLAN-LONG-TASK.md](2026-12-06-PLAN-LONG-TASK.md) 合并执行（C1→C2→C3→预算/BUDGET_EXHAUSTED/压缩/progress→前端合并批；交叠点统一设计：插话清理守卫=C3 与续跑保留合并版、mergeMessages 字段清单两份合一、finisher 结构按 C2 新建）
- 审查方式：三路对抗性审查（后端对话循环 / 持久化与工具审批 / 前端会话状态机）产出 30+ 条发现，关键项已逐条人工核实代码
- 关联：起因是「停止按钮」语义的三轮迭代（0.2.12–0.2.14 已修 spinner / 自动接入 / 刷新持久化三道洞，提交 00196f4 / 2be9387 / e3530af）

---

## 一、已核实的重点问题（人工核过代码）

### P1-A｜SSE 5 分钟超时 = 放锁的幽灵流（架构根源）
`HiMateController` emitter 绝对超时 5 分钟 → `abortStream` 执行**完整** finisher（completeAll / 摘 hub / notifiers / **unlockSession** / 回合标 COMPLETED），但底层 TokenStream 无任何取消机制、继续生成——

1. 新请求拿到已放的锁 → 新旧两个 agent 循环并发写同一 `AutoCompactingChatMemory`：交错序列触发「messages 参数非法」或孤儿工具结果被静默丢弃；
2. 被弃流的确认通知器是会话键的，旧回合的危险命令确认卡推到新回合窗口，用户在新上下文里批准旧命令；
3. 超时把仍在生成的回合写死 COMPLETED（真实 FAILED / 截断丢失）；`AgentRoundTracker` 无归属校验，旧流迟到 bump 污染新回合的轮次与 `agent_turns.rounds`。

### P1-B｜`.env` 敏感判定缺忽略大小写
`FileTools.SENSITIVE` 第 80 条 `^\.env($|\..*$)` 是 9 条中唯一没有 `CASE_INSENSITIVE` 的——写 `.ENV` / `.Env.local` 零确认零提示（Windows 文件系统大小写不敏感，实际命中的就是 `.env`）。

### P1-C｜前端排队重发无视叫停 + 观看态发送走错分支
- 90s 排队轮询（useSSE.ts）到点无条件重发，不看叫停记录；等待期间点停止拦不住；
- 观看态 `currentBusy=false`（watchSession 不 setProcessing）→ 纯文本发送跳过插话分支走 steer → `cancelSessionStream` 的 `completeAll` 砍断发起窗口订阅；
- `dismissedStreams` 曾是内存态（已修：e3530af 持久化）。

### 其余已核实（修复后写入 docs/reviews 审查报告，附编号与处置）
interject TOCTOU 泄漏；StreamHub.join 重放与订阅之间的丢 token / 乱序窗口；deleteSession 不感知进行中的流（记忆文件 / messages 行「复活」，三层失配）；AgentTurnReconciler 30s 宽限对快速重启失效（僵尸 RUNNING 行 + 中断横幅丢失）；ShellConfirmService 超时与 settle 并发（UI 显示已批准、命令实际被拒）；markRunning 不验 confirmId 归属；mergeMessages 合并丢 toolCalls / media / error；tool_result id 兜底口径不一致导致工具永远「执行中」；grep 跟随允许目录内的文件符号链接读外部文件；Windows 尾随空格绕过新建敏感判定；`stream.start()` 抛异常 ghost hub；interject javadoc 与实现不符。

---

## 二、修复分组（5 个 commit，P1+P2 全修）

### C1 `fix(tools)`：安全确认面加固
- `FileTools.SENSITIVE` `.env` 条目补 `CASE_INSENSITIVE`
- `isSensitive` 同时检查原名与去尾随空格/点的变体（防 `evil.bat ` 新建绕过）
- `grep` visitFile 对符号链接文件跳过（防链接外读）
- `ShellTools.executeCommand` disabled/off 两条 return 补 history.append
- `ensureSession` 校验 `SAFE_ID`（防 `a b` / `a_b` 记忆文件碰撞串话）

### C2 `fix(chat)`：停止/超时不再放锁——detach 与 release 分离（本计划核心）
- `streamToken` 收尾器拆两段：
  - `detach()`：幂等（completeAll / 摘 hub / 摘 notifiers / 清 interjections / 摘 roundTracker）
  - `release()`：unlockSession + 回合终态化
- 自然结束回调（onComplete / onError）走 detach+release；`abortStream`（SSE 超时）**只 detach**——锁与回合留给幽灵流自己的自然收尾，新请求在此期间正确得到「会话忙→观看」而不是并发写
- 安全阀：detach 时登记 30 分钟看门狗（复用现有 ScheduledExecutor），到点仍未自然收尾则强制 release + 回合标 INTERRUPTED（防上游挂死锁泄漏）
- `onError` 仍先写 FAILED；超时 detach 不再写 COMPLETED（真实终态由自然收尾写入）
- `AgentRoundTracker`：register 绑定 turnId，`bump` 校验归属；`AgentTurnStore.updateRounds` 加 `status IN (RUNNING, AWAITING_APPROVAL)` 守卫
- `finishTurn` 终态时清 `pending_tools_json`；`onError` 路径补一次 pending 清理
- 单测：finisher 两段语义 / 看门狗强制释放 / updateRounds 守卫 / bump 归属

### C3 `fix(chat)`：流生命周期一致性
- `StreamHub.join` 重构：订阅进 bufferLock、per-subscriber 待发队列、重放完按序补发（消除丢 token / 乱序）
- finisher 顺序改为先 `streamHubs.remove` 再 `completeAll`（消除 join 死 hub 窗口）；`stream.start()` 包 try-catch，失败跑收尾器
- `streamToken` 开工即 `clearInterjections`（杀 interject TOCTOU 泄漏）；interject javadoc 更正真实语义（最终作答轮后的插话会被丢弃，不写记忆）
- `deleteSession`：会话生成中（锁被占或 hub 存在）抛「会话正在生成中」；`putSessionMessages` 校验会话行存在
- `FileChatMemoryStore` tmp 文件名加随机后缀（防并发写半截原子转正）
- `AgentTurnReconciler` 宽限改为**进程构造时刻**之前才算遗留（修 <30s 快速重启僵尸行，严格优于 30s 猜测）
- `ShellConfirmService.await` 超时分支重查 approved（竞态以回执为准）；`settle` 对已 expired 返回 false；`settleApproval` 返回 boolean，`markRunning` 仅在确实回执匹配审批时执行

### C4 `fix(web)`：排队/观看/插话的前端语义
- 90s 排队轮询到点重发前查 dismissedStreams：已叫停则放弃重发并放「消息已因停止取消」错误气泡；重发前若该会话已有活流（abortRefs 命中）则顺延等待（修双排队互踩）
- `currentBusy` 纳入观看态（visibleActiveStreams 判定）——观看中纯文本发送走插话而不是 steer 砍断发起窗口
- `abort()` 移除「无 controller 时全量 abort」兜底（场景页卸载重建后误杀后台会话流）
- 插话失败仅 `NO_ACTIVE_STREAM` 回落普通发送，其余错误原地提示（网络抖动不再变成打断）
- `archiveSession` 守卫补 `activeStreams` 检查；重试按钮携带原消息 skills；修正 dismissedStreams 过时注释

### C5 `fix(web)`：消息合并与工具轨迹保真
- `mergeMessages` 对 `toolCalls/fileUrl/type/error/errorCode/errorDetail/roundStats` 做「空侧补非空侧」
- `tool_result` 按 id 精确匹配失败时按「最新同名 running 调用」兜底配对
- `dismissStream` 改记**服务端** startedAt（从 activeStreams 取被叫停流），过滤比较两侧同为服务端时钟——LAN 时钟偏差免疫

---

## 三、记录在案不修（写入 docs/reviews 审查报告）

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

---

## 四、验证

- 后端全量 `mvn test -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target` 绿 + C2/C3 新增单测（ShellConfirmService 竞态语义 / AgentTurnStore 守卫 / Reconciler cutoff / StreamHub join 队列）
- 前端 `npm run build` 绿
- 本地全链构建 0.2.15 jar+MSI 产物核验（**不安装不部署**，等指令）
- 部署后冒烟：5 分钟长回合超时后立即重发不再串台；停止后排队消息不再自动发出；观看窗口插话生效；写 `.ENV` 弹确认；删除生成中会话被拒绝

## 五、提交切分

C1 → C2 → C3 → C4 → C5 五个主题 commit（中文 conventional commits），每个 commit 前全量单测 + 前端构建绿；收尾写 `docs/reviews/2026-12-06-session-adversarial-review.md`（全部 30+ 条与处置清单）。
