# HiMate durable 状态盘点与缺口清单

- **日期**：2026-12-15
- **范围**：`/works/workspace/ai/himate` 后端持久化实现 + 线上 SQLite 库 `~/.himate/db/himate.db` 实测
- **参照框架**：agents-best-practices（harness / durable state 视角）
- **性质**：审计报告，只盘点不改动

---

## 一、持久化基座

单文件 SQLite：`~/.himate/db/himate.db`（`db/DbConfig.java:38`，`jdbc:sqlite:` + `sqlite-jdbc`）。
17 张表，DDL 集中在 `db/DbConfig.java` 启动时 `CREATE TABLE IF NOT EXISTS` + `addColumnIfMissing` 幂等补列。

线上实测行数（2026-12-15）：

| 表 | 行数 |
|---|---|
| sessions | 57 |
| messages | 1077 |
| todos | 31 |
| agent_turns | 487 |
| memory_checkpoints | 225 |
| cron_jobs | 1 |
| tool_call_stats | 2602 |
| llm_call_stats | 2783 |
| shell_history | 200 |

---

## 二、已经 durable 的状态

| 状态 | 载体 | 位置 |
|---|---|---|
| 会话元数据 | `sessions` 表 | `db/SessionMetaStore.java` |
| 消息副本 | `messages` 表 + 文件双写 | `memory/SessionMessageStore.java`、`memory/FileChatMemoryStore.java` |
| 回合生命周期 | `agent_turns` 表（status/rounds/task_goal/pending_tools_json/approvals_json） | `db/AgentTurnStore.java` |
| 记忆压缩检查点 | `memory_checkpoints` 表（原始消息 JSON + 摘要） | `memory/MemoryCheckpointStore.java` |
| 任务清单 | `todos` 表 | `db/TodoStore.java` |
| 定时任务 | `cron_jobs` 表（排程/开关/上次执行状态） | `db/CronJobStore.java` |
| 运行配置 | `app_config` 表 | 各 Settings 类 |
| 审计 | `tool_call_stats` / `llm_call_stats` / `shell_history` | `db/LlmUsageStatsStore.java` |
| 审批记录 | `agent_turns.approvals_json` + `ShellConfirmService` 内存 pending | `tools/ShellConfirmService.java` |
| 用户/团队记忆 | `USER.md` / `MEMORY.md` 文件 | `memory/UserMemoryStore.java` |
| 共享记忆 | OpenViking HTTP（配置落 `app_config`） | `memory/OpenVikingClient.java` |

---

## 三、已经做对的关键设计（勿动）

1. **崩溃对账分界**：`AgentTurnReconciler` 以「本进程构造时刻」为界，把上次进程遗留的 RUNNING / AWAITING_APPROVAL 回合标 INTERRUPTED，其未决审批置 EXPIRED。严格优于按 30 秒猜测（快速重启 <30s 时旧口径会误伤）。
2. **不跨进程携带授权**：审批落盘只做审计记录，重启后未决审批一律 EXPIRED，默认拒绝姿态不变。这是刻意的安全取舍，不是缺陷。
3. **任务目标锚点**：`agent_turns.task_goal` 独立成列，续跑回合继承（`AgentTurnStore.resolveGoal`），不依赖第一条 user message 这一最脆弱位置。
4. **检查点可召回**：`memory/HistoryRecallTools.java` 的 `recallHistory` 工具可按关键词回捞被压缩归档的原始消息。
5. **文件双写原子性**：`FileChatMemoryStore` 先写临时文件再原子替换；解析失败改名为 `.corrupt-<ts>` 备份，不静默覆盖唯一副本。

---

## 四、缺口清单（按严重度排序）

### G1（最高危）durable 状态被压缩吃掉：todos 只写不读

- 现象：`todos` 表全仓无生产读取方。`TodoStore.find(sessionId)` 仅在 `db/TodoStoreTest.java` 中被调用。
- 后果：任务清单只在写入时落盘；重启后既不注入 prompt，也无恢复入口。模型仅靠上下文里的 `todoWrite` 返回文本续命，一次压缩即丢失。
- 关联：`db/TodoStore.java:52`、`tools/TodoTools.java:69`

### G2 会话删除不级联清理，孤儿数据堆积

`HiMateService.deleteSession()`（`service/HiMateService.java:3215`）清理了 messages、cron、memory 文件、checkpoints，**未清 `todos` 与 `agent_turns`**。

线上实测孤儿（会话已删、行还在）：

| 对象 | 孤儿 / 总数 |
|---|---|
| `agent_turns` | 31 / 487 |
| `memory_checkpoints` | 3 / 225 |
| `/data/files/memory/*.json` | 53 / 109 |

（`todos`、`messages`、`cron_jobs` 当前 0 孤儿，属偶然，非机制保证。）

### G3 残留 RUNNING 行

线上库有 1 行 `status='RUNNING'`（id `t3a2cdca8bc62486a9155dae8793a2ea9`，session `1797318804001-ieckwz`，rounds=49）。
`AgentTurnReconciler` 仅在启动时执行一次，这行疑似进程存活期间产生且未清理，或对账后新起未收尾。**待查 rounds=49 是否卡死**。

### G4 预算不持久

`llm_call_stats` 无 `session_id` / `turn_id` 列，无法回答「这一轮花了多少 token / 多少次模型调用」。
`tools/SearchBudgetGuard.java` 的计数器纯内存（`Map<String, AtomicInteger>`），重启即归零。

### G5 审批决策态只在内存

`tools/ShellConfirmService.java` 的 `pending` / `sessionGrants` / `roundGrants` 全为 `ConcurrentHashMap`。落盘的 `approvals_json` 仅审计。
取舍本身正确（见三·2），但需明确：跨重启的长任务必须重新审批，属已知成本而非待修缺陷。

### G6 无 workflow / plan artifact

全仓 grep `workflow` / `packet` 零命中。HiMate 是单循环模型，无「版本化计划 + 有界工作包 + 独立验证」层。
这是定位选择，不是 bug；若未来引入多 agent 编排，此为缺口。

### G7 eval 覆盖面窄

仅 `backend/src/test/java/top/dddpeter/himate/service/eval/IntentEvalTest.java` 一个评测类（意图识别）。无 harness 级回归评测、无 trace 评分。

---

## 五、建议动作（按性价比排序）

| # | 动作 | 改动量 | 收益 |
|---|---|---|---|
| 1 | `AssistantRegistry` 构建 prompt 时注入 `todoStore.find(sessionId)`，让任务清单跨压缩存活 | 小（读回路径已存在） | 最高——直接治 G1 |
| 2 | `deleteSession` 补 `todos` + `agent_turns` 两行 DELETE | 极小 | 高——治 G2 根因 |
| 3 | 一次性脚本清孤儿行（`agent_turns` / `memory_checkpoints` / memory JSON） | 小 | 中——治存量 |
| 4 | `llm_call_stats` 加 `session_id` 列 | 中（迁移 + 写入点） | 中——治 G4 |
| 5 | 排查 rounds=49 的 RUNNING 行成因 | 需读代码 | 中——治 G3 |
| 6 | 补 harness 级 eval（跨压缩任务清单存活、崩溃对账、重启后审批失效） | 中 | 中——治 G7 |

---

## 六、明确不做的事（避免后续误判为缺陷）

- 不引入外部 workflow 引擎来补 G6——单循环尚未被评测证伪，不满足 agents-best-practices 的「多 agent 编排前置条件」。
- 不为 G5 把审批授权跨进程持久化——会破坏「重启默认拒绝」的安全姿态。
- 不为 G4 引入 Prometheus/OTel——SQLite 现有两表够用，加列即可。

---

## 复现命令

```bash
# 孤儿统计
python3 - <<'EOF'
import sqlite3, os, pathlib
p = pathlib.Path(os.path.expanduser("~/.himate/db/himate.db"))
c = sqlite3.connect(f"file:{p}?mode=ro", uri=True)
q = lambda s: c.execute(s).fetchall()
for t in ["todos","agent_turns","messages","memory_checkpoints","cron_jobs"]:
    o = q(f"select count(*) from {t} x left join sessions s on s.id=x.session_id where s.id is null")[0][0]
    print(f"{t:20} 孤儿 {o}/{q(f'select count(*) from {t}')[0][0]}")
print(q("select id, session_id, rounds from agent_turns where status='RUNNING'"))
EOF

# memory 文件孤儿
python3 - <<'EOF'
import sqlite3, os, pathlib
c = sqlite3.connect(f"file:{os.path.expanduser('~/.himate/db/himate.db')}?mode=ro", uri=True)
sess = {x[0] for x in c.execute("select id from sessions")}
md = pathlib.Path("/data/files/memory")
files = list(md.glob("*.json")) if md.exists() else []
print(f"{len(files)} 个文件, 孤儿 {sum(1 for f in files if f.stem not in sess)}")
EOF
```
