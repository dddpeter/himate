# PLAN: durable 能力完善（对标 agentscope-durable 评审后）

- **日期**：2026-12-15
- **背景**：`docs/reviews/2026-12-15-durable-vs-agentscope-review.md` 评审落地的改进计划
- **基线**：`docs/reviews/2026-12-15-durable-state-audit.md`（缺口 G1-G7）
- **范围**：himate 单机审计级持久化的正确性补强；不引入执行级恢复架构
- **状态**：待师兄确认后执行

---

## 零、总览

| # | 事项 | 治什么 | 改动量 | 风险 | 优先级 |
|---|---|---|---|---|---|
| 1 | todos 读回注入 prompt | G1 | 小 | 低 | P0 |
| 2 | deleteSession 级联补漏 | G2 | 极小 | 低 | P0 |
| 3 | TodoStore.replace 加事务包裹 | 评审新增 | 极小 | 低 | P0 |
| 4 | 对账器故障注入回归 | G3'+G7 | 中 | 低 | P0 |
| 5 | 一次性清孤儿脚本 | G2 存量 | 小 | 中（误删需回滚） | P1 |
| 6 | llm_call_stats 加 session_id/turn_id 列 | G4 | 中 | 低 | P1 |
| 6 | 崩溃对账 eval 扩展 | G7 | 中 | 低 | P1 |
| 7 | 审批持久化（durable interaction） | G5 | 大 | 中 | ~~P2（待议）~~ **已否决（2026-12-15 师兄拍板）** |
| 8 | 提交幂等（requestId 判重） | 评审新增 | 中 | 中 | ~~P2（待议）~~ **暂缓（2026-12-15 师兄拍板）** |
| 9 | 事件 cursor 回放 | 事件流 | 大 | 高 | ~~P3（待议）~~ **已否决（2026-12-15 师兄拍板）** |

P0 = 正确性补强，任何口径下都是对的；P1 = 有价值、可排期；P2/P3 = 待议项，需师兄拍板后再动。

---

## 一、P0：todos 读回注入 prompt（治 G1）

**现状**：`TodoTools.todoWrite` 调 `store.replace(sessionId, items)` 只写；全仓无生产代码调用 `TodoStore.find`——任务清单只在写入时落盘，重启/压缩后模型看不见清单，只能靠上下文里的回执文本续命。

**改法**（读回路径已存在，改动最小）：
1. `AssistantRegistry` 构建 prompt 时（会话锁内、首轮构建记忆时）读 `todoStore.find(sessionId)`，非空则拼进 system message：清单格式直接复用 `TodoTools.render(items)`（与写入回执同格式，模型零学习成本）
2. 注入时机：`ensureSession` / 记忆构建入口，随会话首轮构建一次；后续 `todoWrite` 落库后提示模型「清单已持久，后续轮次会自动注入」
3. 前端无改动（清单在气泡里依然可见，本项只救模型侧可见性）
4. **边界**：清单为空不注入任何文本；注入文本计入上下文预算（清单 ≤100 条 × 毁字上限，可忽略）

**验收**：
- 新增 `AssistantRegistryTodoInjectionTest`：空清单不注入、非空清单渲染进 system message、todoWrite 后下轮注入更新
- 手动验证：建会话 → 写清单 → 手动压缩 → 续聊，模型能复述清单内容

**改动文件**：`service/AssistantRegistry.java`、`tools/TodoTools.java`（render 改 public 或提取共用）、新增测试

## 二、P0：deleteSession 级联补漏（治 G2 根因）

**现状**：`HiMateService.deleteSession`（:3215）清了 messages/cron/memory 文件/checkpoints，未清 `todos` 与 `agent_turns`——孤儿行堆积（线上实测 31/487、53/109 文件孤儿）。

**改法**（极小，两行）：
```java
// HiMateService.deleteSession 内追加：
todoStore.deleteBySession(sessionId);
turnStore.deleteBySession(sessionId);
```
- 需在 `TodoStore` 加 `deleteBySession(String)` 方法（现无此方法；`CronJobStore.deleteBySession` 是现成范式）
- `AgentTurnStore` 查有 `deleteBySession`（grep 未命中，需新增——若实际已有则直接用）

**验收**：`HiMateServiceTest` 新增删除级联用例（插入 todos/agent_turns → deleteSession → 两表无残留行）

## 三、P0：TodoStore.replace 事务包裹（评审新增缺口）

**现状**：`TodoStore.replace`（db/TodoStore.java:37）先 DELETE 后逐条 INSERT，无事务包裹——进程死在中间 = 半截清单落盘。agentscope 的 atomic commits 是明确设计目标，himate Store 层多数方法同类问题,但 todos 是「清单状态」不是「日志」，半截状态最伤。

**改法**：
```java
public void replace(String sessionId, List<TodoItem> items) {
    jdbc.execute((ConnectionCallback<Object>) con -> { ... 单事务内 DELETE+INSERT ... });
    // 或 TransactionTemplate，与仓库现有事务用法保持一致
}
```
- 先 grep 仓库现有 `TransactionTemplate` / `@Transactional` 用法，沿用既有约定,不引入新依赖
- `replace` 是全量替换语义，事务包裹后中途死掉可保证原子性（全旧或全新）

**验收**：TodoStoreTest 新增「replace 幂等且原子」用例（无法真杀进程，用 rollback 模拟：插入后抛异常断言表内无半截行）

## 四、P0：对账器故障注入回归（治 G3' + G7 的一部分）

**现状**：`AgentTurnReconciler` 对账逻辑正确但零测试覆盖。线上存在 1 行 RUNNING（rounds=49）说明「对账后新起未收尾」的窗口真实存在。agentscope 用 Docker 故障注入矩阵验证恢复，himate 至少要在单测层面模拟同款故障。

**改法**：新增 `AgentTurnReconcilerTest`（纯单测，不起 Spring 上下文）：
1. 临时 SQLite 库插入 RUNNING/AWAITING_APPROVAL 回合各一（时间戳早于对账器构造时刻）
2. 构造 `AgentTurnReconciler`（new，注入 store）→ 手动调 `reconcileOnStartup()`（绕过 @EventListener 自动触发）
3. 断言：回合变 INTERRUPTED、未决审批变 EXPIRED
4. 反向用例：时间戳晚于构造时刻的 RUNNING 回合不被误伤（严格优于 30s 猜测的口径钉死）
5. 反向用例：INTERRUPTED/COMPLETED 状态的回合不受对账影响

**验收**：测试绿 + 覆盖正反两向
**改动文件**：`service/AgentTurnReconciler.java`（如需暴露测试口）、新增测试

## 五、P1：一次性孤儿清理脚本（治 G2 存量）

**现状**：线上库已有孤儿：agent_turns 31/487、memory_checkpoints 3/225、memory JSON 53/109。

**改级**：P1 而非 P0——增量修复比存量修复优先（根因不修，存量清了也白清）。
**改法**：`scripts/cleanup-orphans.sh`（或 .py）：
- 只删「会话不存在」的 todos/agent_turns/agent_turns 的 approvals_json、memory_checkpoints、memory JSON 文件
- 先 `--dry-run` 输出清单 + 计数，确认后 `--apply`
- 逻辑极简：`DELETE FROM x WHERE session_id NOT IN (SELECT id FROM sessions)` + 文件 glob 对照
**验收**：本机 `~/.himate/db/himate.db` 跑 dry-run 出真实计数，apply 后复跑为零
**回滚**：脚本前置 `sqlite3 .backup` 到时间戳备份

## 六、P1：llm_call_stats 加 session_id/turn_id 列（治 G4）

**改法**：`DbConfig.addColumnIfMissing` 幂等补列（仓库现成机制）；写入点 `LlmUsageStatsStore` 记录调用时带上 session_id/turn_id（写入点需 grep 定位，计划阶段未核实具体行号——执行时定位）。
**验收**：新增用例：同 session 写两条 → 按 session_id 查询可回；历史行 session_id 为 NULL 不炸
**注意**：历史 NULL 行保留不迁移，新行必带；统计页前端如需展示“每会话花费”，另开任务不混入本项。

## 七、P1：崩溃对账 eval 扩展（治 G7）

**现状**：全仓仅 `IntentEvalTest` 一个评测类，无 harness 级 eval。
**改法**：新增 `DurableReconcileEvalTest`（参考 IntentEvalTest 结构）：
- 场景一：建会话 → 停在工具中问确认（模拟 AWAITING_APPROVAL）→ 重建上下文对账 → 断言审批 EXPIRED + 模型拒绝执行
- 场景二：重启模拟：建会话 → 上下文压缩 → 注入 todos → 续跑断言清单存活
- 场景级断言,非单测
**验收**：测试绿；作为发版前全量的一部分
**注意**：需要真实 LLM 调用（与 IntentEvalTest 同款约束），排期时考虑网关稳定性。

## 八、P2（已否决 2026-12-15）：审批持久化（durable interaction）

> **师兄拍板：不做。** ShellConfirmService 全内存、重启 EXPIRED 是刻意取舍——单机场景等待条件恢复价值不抵改动量（前后端+安全面），以下草案仅留档。

**评审判断**：agentscope 证明「审批等待条件落盘 + respond 幂等 + 应用层鉴权」可兼得安全与跨天审批。himate 的 ShellConfirmService 全内存,重启 EXPIRED 是刻意取舍——但「审批**请求**持久 + respond 幂等」不需全套 Brain-Hands,值得做。
**改法草案**（待师兄拍板）：
- `agent_turns.approvals_json` 已有审计列,可扩一个 `pending_approvals` 状态列或新表 `shell_approvals`
- respond 幂等:同 requestId 同内容 = 原 Turn（agentscope 同款语义）
- 重启后 pending 变 EXPIRED 依然保留——但**前端横幅「有未决审批,点此重发」**让用户一秒恢复,不恢复自动接续
**不做**：不跨进程携带授权（重启后仍需人工点头）——这是与 agentscope 全套 durable interaction 的本质区别,himate 只恢复「等待条件」,不恢复「授权」。
**改动量大，涉及前后端+安全面，单独立项**。

## 九、P2（暂缓 2026-12-15）：提交幂等（requestId 判重）

> **师兄拍板：暂缓。** 无重复提交实测案例，属风险推演；哪天观测到重复消息/重复扣费再立项，草案留档。

**评审判断**:agentscope 的 requestId 幂等解决「提交成功但响应丢失」类问题。himate 前端 SSE 断线重发、插话队列 16 条上限、出箱重入等场景存在真实重复提交风险,但日常对话流「新消息即新任务」是主形态,全量引入可能过度。
**改法草案**（待师兄拍板）：
- `chat/stream` 与 `chat` 端点加可选 `clientMessageId` 参数,后端 messages 表加 client_message_id 列
- 同 clientMessageId 已存在 → 返回已存在消息（不重复合入记忆）
- 不引入 requestId 冲突检测（同 ID 不同内容 = 仍接受，弱化版,避免网络重试报错激怒用户）
**改动量中，需评估前端 useSSE 重发链路,单独立项**。

## 十、P3（已否决 2026-12-15）：事件 cursor 回放

> **师兄拍板：不做。** 单机场景 StreamHub replayBuffer + 确认卡补发 + 前端 3s 轮询已够用；飞书补投递丢附件属飞书通道独立任务，不混 durable 主题。

**评审判断**：agentscope 的 cursor + snapshot + revision 是分布式事件流的正解,但 himate SSE join + 3s 轮询补投递在单机场景够用；且前端记忆里有「飞书补投递丢附件」事故根因（catchUpOne 重建 InboundMessage 附件全丢）——事件 cursor 模型下结构性不会发生,但那是飞书通道的事,与 chat 流无关。
**不做**:chat 流的 cursor 回放——除非未来出现「多端同步观看历史流」需求,单机双窗口同看已由 StreamHub 覆盖。
**唯一可能动的**:飞书补投递链路补附件字段（HistoryMessage 加 msgType/attachments + catchUpOne 传 extractAttachments）——这属于飞书通道独立任务,不混入 durable 主题。

## 十一、执行顺序与提交策略

按依赖关系排：
1. **第一批（正确性三件套，可一上午做完）**：P0-2 级联补漏 → P0-3 事务包裹 → P0-4 对账器回归 → 各自独立 commit
2. **第二批**：P0-1 todos 注入 prompt（涉及 prompt 构建链路，单独做+单独测）
3. **第三批（存量+统计）**：P1-5 孤儿清理脚本 → P1-6 session 统计列
4. **第四批**：P1-7 崩溃对账 eval
5. **第五批（待议）**：P2/P3 项师兄拍板后再动
**提交约定**：中文 conventional commits,一个事项一个 commit,fix(db) / fix(chat) / test(durable) 分开提。
**commit 不跑测试**（师兄 2026-12-15 明令）,验证在编码中定向跑：`mvn test -Dtest='XxxTest' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`

## 十二、明确不做（与评审档六节对应)

- 不引入 lease/fencing/多主机认领——单机无竞争者
- 不引入 Brain-Hands 分离/PostgreSQL Backend/RocketMQ/沙箱/五层任务模型/跨语言协议
- 不为 G5 把审批授权跨进程持久化（P2 荈案只恢复「等待条件」不恢复「授权」,详见第八节）
- 不为 G4 引入 Prometheus/OTel
- 不引入 workflow 引擎补 G6

---

## 附：执行前置核实清单（防计划与代码脱节）

本计划行号/锚点已于 2026-12-15 核实：
- [x] `TodoTools.java:77` 调 store.replace 只写不读
- [x] 全仓 grep 无 `todoStore.find` 生产调用（仅测试）
- [x] `HiMateService.deleteSession`（:3215-3233）未清 todos/agent_turns
- [x] `TodoStore` 无 deleteBySession 方法（需新增）
- [t] `AgentTurnStore.deleteBySession` —— grep 未命中,执行时需确认（可能已有/可能需新增）
- [x] `TodoStore.replace`（:37-49）先 DELETE 后 INSERT 无事务包裹
- [x] `AgentTurnReconciler` 构造时刻对账、@EventListener(ApplicationReadyEvent) 触发
- [x] 对账器无测试文件
- [ ] `LlmUsageStatsStore` 写入点具体行号（执行时定位）

## 附：风险与回滚

| 项 | 风险 | 回滚 |
|---|---|---|
| todos 注入 prompt | 上下文占用增加（上限 100 条,可忽略） | 注入开关回退即恢复原状 |
| deleteSession 级联 | 无（只加删除） | revert commit |
| replace 事务 | SQLite 单连接下锁竞争（可忽略,本地写频率极低） | revert commit |
| 对账器回归 | 无（纯测试新增） | 不适用 |
| 孤儿清理 | 误删唯一会话数据 | 前置 .backup + --dry-run 双保险 |
| 统计列迁移 | 历史行 NULL | addColumnIfMissing 幂等,无迁移风险 |
