# HiMate durable 对标 agentscope-durable 评审

- **日期**：2026-12-15
- **作者**：小嗨（HiMate 智能助手）
- **对标对象**：`D:\code\agentscope-java\agentscope-durable`（AgentScope Durable 框架，本地源码 v5.x 砾石）
- **参照基线**：`docs/reviews/2026-12-15-durable-state-audit.md`（缺口 G1-G7）
- **性质**：评审对比，只分析不改动
- **评审性质**：定性对比 + 本地源码锚点核实（非逐行全量 diff）

---

## 一、结论（三句话）

1. **两者不是同一层东西**：himate 的 durable 是「审计级持久化」——状态落盘供查看/展示/断点续跑提示，重启后承认中断；agentscope-durable 是「执行级持久化」——状态落盘为了**自动恢复执行**，跨进程、跨主机、跨天。
2. **himate 有四个缺口在任何口径下都是真差距**：todos 只写不读（G1）、会话删除不级联（G2）、残留 RUNNING 无持续对账（G3）、对账器无故障注入回归（G7 变体）——这四件事与「要不要自动续跑」无关，属于单机单进程也能做对的正确性。
3. **agentscope 的重型机制（lease/fencing、多主机认领、Brain-Hands 分离）对 himate 是纯复杂度**：单机个人助手无竞争者，引入即过度设计，明确不抄。

## 二、身份与定位对比

| 维度 | himate | agentscope-durable |
|---|---|---|
| 定位 | 个人助手「审计级」持久化 | 通用可嵌入「执行级」持久化框架 |
| 目标场景 | 单机单进程，重启后承认中断 | 跨进程/跨主机/跨天自动恢复执行 |
| 基座 | 单文件 SQLite，17 张表 | SQLite/PostgreSQL 双后端 + 模块化扩展（sandbox/RocketMQ/MCP/objects） |
| 恢复语义 | 启动对账标 INTERRUPTED + 前端「断点续跑」按钮 | lease 过期 → 兼容 host 自动认领 → 从 checkpoint 续跑同一 Turn |
| 任务单元 | 会话 + 回合（agent_turns） | Session/Thread/Turn/Run/Step 五层 |
| 工具结果 | 随进程死亡丢失 | completed/accepted/applied 三态；替代者消费已存结果不重跑 |
| 审批 | 内存 pending，重启即 EXPIRED（默认拒绝） | durable interaction，Brain 死了也能 respond，跨天审批接上 |
| 验证深度 | 对账器人工验证 | Docker 故障注入回归矩阵（杀 JVM、断 ACK、双 Hands 竞争、核对 broker msg ID/执行次数/committed effects） |
| 事务边界 | Store 层单语句（多语句无包裹事务） | Backend 层原子提交 + 幂等回执 |
| 幂等 | 无 requestId 判重 | 提交幂等（同 ID 同内容=原 Turn，同 ID 不同内容=冲突）+ 模型调用 Idempotency-Key |
| 事件回放 | SSE join + 3s 轮询补投递 | 事件 cursor + snapshot + revision（过期 cursor 触发快照重同步） |
| 多任务 | 会话锁串行 | Thread 队列 + steer（运行中转向）+ 跨 Thread 并发 |

## 三、himate 已对齐的正确性原则（audit 报告三·1-5 依然成立）

- **崩溃对账以「本进程构造时刻」为界**（`AgentTurnReconciler`）——与 agentscope「lease 到期才认领」同思路，不按固定秒数猜
- **重启默认拒绝、审批不跨进程携带**——与 agentscope fencing「过期身份不算数」安全姿态一致
- **文件双写原子替换 + .corrupt 备份**——对应 atomic commits
- **task_goal 独立锚点 + 续跑回合继承**（`AgentTurnStore.resolveGoal`）——对应 stable execution identity
- **memory_checkpoints 原文可召回**——对应 replayable events

## 四、缺口在新视角下重估（G1-G7 × agentscope 视角）

| # | 缺口 | 旧判 | 新判 | 依据 |
|---|---|---|---|--- |
| G1 | todos 只写不读 | 待修 | **真 bug，优先级最高** | agentscope 中 Turn 即持久任务单元，等待条件落盘天经地义；himate 恰好把「任务清单」做成了只写档案 |
| G2 | 删除不级联 | 待修 | **真 bug** | agentscope Session 删除是原子级联；himate `deleteSession` 漏 todos/agent_turns |
| G3 | �ouch RUNNING | 待查 | **真缺口** | agentscope 是持续 lease 机制，不存在「对账后新起未收尾」；himate 对账只跑一次 |
| G3' | 对账器无回归 | —（新识别） | **真缺口**（本评审新增） | agentscope 用 Docker 故障注入矩阵验证恢复正确性；himate 对账器零测试覆盖 |
| G4 | 预算不持久 | 待修 | 真缺口，中优先 | session_id/turn_id 列缺失是真差距，但 Prometheus 级遥测是过度设计 |
| G5 | 审批只在内存 | 刻意取舍 | **值得重新掂量** | agentscope 证明 durable interaction + 应用层鉴权 + 幂等回执可兼得安全与跨天审批；himate 无需全套，但「审批请求本身持久 + respond 幂等」值得做 |
| G6 | 无 workflow | 定位选择 | 维持原判：不做 | 单循环未被评测证伪 |
| G7 | eval 覆盖窄 | 待修 | 维持原判 | harness 级 eval（跨压缩清单存活、崩溃对账、重启审批失效）值得补 |
| — | 事务边界 | —（新识别） | **新缺口（本评审新增）** | `TodoStore.replace` 先 DELETE 后逐条 INSERT 无事务包裹，进程死在中间 = 半截清单落盘；agentscope 的 atomic commits 是明确设计目标 |
| — | 幂等提交 | —（新识别） | **新缺口（本评审新增）** | 剧烈操作（删除会话/压缩）撞锁返回 busy，但普通发送撞锁是静默重试——无 requestId 判重，断线重发会产生重复消息（参照 agentscope 提交幂等） |

## 五、明确不抄的清单

1. **lease/fencing/多主机认领**：单机无竞争者，纯复杂度
2. **Brain-Hands 分离**：himate 工具全在本进程，无远端沙箱
3. **PostgreSQL Backend**：单机单用户，SQLite 够用
4. **五层任务模型（Session/Thread/Turn/Run/Step）**：himate 会话锁串行，无需 Thread 队列与 steer
5. **RocketMQ/事件总线**：SSE 已够用
6. **沙箱执行**：himate 本地执行走 ShellGuard 三层门，无沙箱需求
7. **跨语言协议冻结**：个人项目，无需跨语言契约
8. **G6 workflow 引擎**：audit 报告六节判断依然成立——单循环未被评测证伪

## 六、值得低成本借鉴的四件事（写入 PLAN）

1. **对账器故障注入测试**：临时库插 RUNNING 行 → 起新 Spring 上下文 → 断言 INTERRUPTED/EXPIRED——把对账器从「人工验证」变回归
2. **todos 读回注入 prompt**：`AssistantRegistry` 构建 prompt 时注入 `todoStore.find(sessionId)`，任务清单跨压缩存活
3. **提交幂等与事件 cursor 回放**：属「待议项」，见 PLAN 第八/九/十节
4. **UNKNOWN 不发明成功**：刚 pull 的 SelfHealingStreamingChatModel 已在往此方向走，方向正确，持续推进

## 六·一、启示借鉴的边界声明

本评审的「借鉴」限于正确性模式（对账可测、清单读回、不发明成功），不引入 agentscope 的架构形态（lease、fencing、Brain-Hands、多后端）。
himate 的「审计级持久化 + 承认中断 + 断点续跑」路线对个人助手是合理定位，不因对标而动摇。

## 七、评审方法论附注

- 对比基线：himate 审计报告（G1-G7）+ 两侧源码锚点核实
- 核实锚点：`TodoTools.java:77`（store.replace 只写）、全仓 grep 无 `todoStore.find` 生产调用、`HiMateService.deleteSession`（:3215）未清 todos/agent_turns、`AgentTurnReconciler` 构造时刻对账、`TodoStore.replace` 无事务包裹
- 未覆盖：agentscope-durable 逐模块源码精读（durable-runtime/adapter/worker 各模块内部实现未审）
- 对比日期：2026-12-15，双方均为当日快照

## 八、与 PLAN 的衔接

改进动作全部落在 `docs/plans/2026-12-15-PLAN-DURABLE-IMPROVEMENTS.md`，本评审档只记判断不记动作。

---

## 附录 A：agentscope-durable 关键机制速览（评审依据）

| 机制 | 做法 | himate 对照 |
|---|---|---|
| 崩溃对账 | lease 过期 + fencing 拒绝过期 owner 写入 | himate 启动对账一次性标记，无 lease |
| 工具结果三态 | completed/accepted/applied，替代者消费已存结果 | himate 无此概念，工具结果随进程死亡 |
| durable interaction | 审批等待条件落盘，Brain 死后 respond 接续 | himate 审批内存 pending，重启 EXPIRED |
| 提交幂等 | 同 requestId 同内容 = 原 Turn；不同内容 = 冲突 | himate 无 requestId 判重 |
| 事件回放 | cursor + snapshot + revision，过期重同步 | himate SSE join + 轮询补投递 |
| 故障注入回归 | Docker 矩阵：杀 JVM/断 ACK/双 Hands 竞争/核 ID | himate 对账器零测试 |
| 模型调用幂等 | 每次生成带 Idempotency-Key，崩后同 key 重发 | himate 无（SelfHealing 在补） |
| 原子提交 | Backend 单事务提交 checkpoint+facts+events | himate Store 层单语句，多语句无包裹 |
