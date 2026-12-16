# PLAN: 长命令优化（M3-2 立项）

- **日期**：2026-12-16
- **来源**：`docs/plans/2026-12-16-PLAN-SIMPLE-TASK-LATENCY.md` 的 M0 量测结论
- **问题**：`executeCommand` 同步阻塞，长命令（30-120s）期间整个回合停摆
- **状态**：已完成（2026-12-16，A/B/C 三档全部落地）

---

## 零、量测依据（M0 实测，2026-12-16）

数据源：`~/.himate/db/himate.db` 的 `tool_call_stats`（3956 条）+ `shell_history`（200 条）。

| 指标 | 数字 |
|---|---|
| executeCommand 调用数 | 2369（占全部工具调用 60%） |
| 其中 ≥30s 的调用 | 113 次 |
| 这 113 次的总耗时 | **6505 秒 = 1.8 小时** |
| 占全部工具耗时比例 | ~70% |
| 失败率 | 0.5%（不是失败重试导致） |

耗时分布：<0.1s 1482 次（52s）、0.1-1s 348 次（123s）、1-5s 262 次（649s）、
5-30s 166 次（2055s）、**≥30s 113 次（6505s）**。

**113 次慢命令的成分**：

| 类型 | 证据 | 单次耗时 |
|---|---|---|
| **npm run build / build:test / build:prd** | 13 条原文，`built in` 出现 15 次 | 30-55s |
| docker pull / push | `Download complete` ×5 | 45-60s |
| uv / pip 包下载 | `Resolved 337 packages` | 45-100s |
| git push（走代理） | 1 条 120s 超时 | 120s |
| ssh / 远端升级 | `openviking v0.5.4.1` | 40-120s |
| sleep 等待 | `sleep 60`、`sleep 45` | 45-60s |

**关键观察：同一命令被反复重跑。** `npm run build:test` 在 `eff-manage-fe` 下连续
出现 6 次（47-48s 各一次），`npm run build` 在 himate/frontend 出现 3 次（30-33s）。
这是「改一行 → 全量 build → 看结果 → 再改」的循环。

**按 cwd 分布**：`/works/workspace/pm` 44 次、`/data/files` 31 次、
`/works/workspace/ai/himate` 28 次、`backend` 2 次。

---

## 一、现状代码（`tools/ShellTools.java`，477 行）

- `executeCommand`（L144）→ `run()`（L233）：`ProcessBuilder.start()` 后
  `waitForStoppable(process, limit, stopSessionId)`（L256）**同步阻塞**到进程结束或超时
- `waitForStoppable`（L343）：每 500ms `process.waitFor(500ms)` 轮询一次，同时检查停止信号
- 超时（L257-260）：`killTree(proc)` 强杀进程树
- 输出读取（L251-254）：两个 `CompletableFuture` 异步读 stdout/stderr（已有异步基础）
- 超时上限：`properties.getMaxTimeoutSeconds()`，默认 120s（实测 `timeout_120s` 14 次）

**结论：阻塞点在 `waitForStoppable`，输出读取已经是异步的。**

---

## 二、方案（三档，按性价比排序）

### M3-2-A：npm build 增量/定向化（最高优先，改动最小）

**问题**：`npm run build` 是 `tsc -b && vite build`，全量构建 30-55s。
`eff-manage-fe` 下 `build:test` 连续跑 6 次，每次 47-48s。

**方向**：
1. 查 `eff-manage-fe/package.json` 的 `build:test` / `build:prd` 脚本，看是否可加
   `--filter` 或增量参数
2. 提示词层面：`CODING_GUIDE` 加一条「前端构建前先确认是否只需 `tsc --noEmit` 或
   单文件检查，全量 build 只在收尾跑一次」
3. 这是**仓库侧 + 提示词侧**的改动，不动 `ShellTools`

**改动量**：小（提示词 1 条 + 视情况改 package.json）
**风险**：低（不改执行模型）

**已完成（2026-12-16）**：
- 查证：`eff-manage-fe/package.json` 的 `build:test` = `vite build --mode test`，无增量参数可加；
  `vite.config.js` 里那段 `build.cache` 配置在 Vite 5 中**不存在该字段**（`BuildOptions` 无 `cache`），
  是无效配置，故「加构建缓存」这条路不通。
- 实测：himate/frontend `npm run build` = 31.8s（tsc -b 0.34s 有增量缓存 + vite build 26s 全量）。
- 落地：`HiMateAssistant.java` CODING_GUIDE 前端构建条后加 3 行纪律——全量 build 只在收尾跑一次，
  过程中用 `npx tsc -b --noEmit`（秒级），点明「改一行→全量 build→再改」是最大浪费。
- 验证：`mvn -q compile` exit 0。

### M3-2-B：长命令后台化（架构改动，中等）

**问题**：`executeCommand` 同步阻塞，46 秒的 build 期间模型无法做任何事。

**方向**：
- 新增 `executeCommandBackground` 工具：启动进程后立即返回 `jobId`，
  模型可继续做别的事，之后用 `checkJob(jobId)` 取结果
- 或：`executeCommand` 加 `background: true` 参数

**改动量**：中（`ShellTools` 加 job 表 + 两个工具 + 超时/清理逻辑）
**风险**：中（进程生命周期管理、孤儿进程清理、会话停止时的 job 清理）

**前置**：需确认模型是否真的会「并行做别的事」——如果它只是启动后立刻 check，
收益为零。**建议先做 M3-2-A，观察是否还需要 B。**

**已完成（2026-12-16，师兄拍板全做完）**：
- `ShellTools` 新增 `executeCommandBackground`（启动即返 jobId）+ `checkJob(jobId)`（取结果）
  两个 `@Tool`，`backgroundJobs` 表上限 32 条、超限淘汰最老已完成作业。
- 安全门与同步路径完全一致：总闸 / 模式 / 工作目录校验 / 停止信号；
  **危险命令不走后台**（确认链路是同步的推卡→等人回执，后台化会脱节），直接拒绝并引导 `executeCommand`。
- 后台线程 `CompletableFuture.runAsync` 等进程结束（复用 `waitForStoppable` 的 500ms 停检轮询），
  超时 `killTree` 强杀，输出走既有 `readCapped` + `detectCharset`，结果写 `ShellHistoryStore`。
- 测试：`ShellToolsTest` 新增 5 例（立即返 jobId 且结果可查 / 未完成返仍在运行 /
  危险命令被拒并引导同步 / 总闸与模式门 / 未知 jobId），`mvn test -Dtest=ShellToolsTest` 31 例全绿。
- 验证：`mvn -q compile` exit 0。

### M3-2-C：sleep 轮询消除（已完成，提示词层面）

**已做**：`HiMateAssistant.java` TOOL_GUIDE 第 79-82 行加了「禁止用 sleep 轮询等待」。
**验证**：`mvn -q compile` exit 0。

---

## 三、建议执行顺序

1. **M3-2-A 先做**（提示词 + 查 package.json，改动小、风险低）
2. 观察一周 `tool_call_stats` 的 ≥30s 调用数是否下降
3. 若仍高，再评估 M3-2-B（后台化）

> 2026-12-16 师兄拍板「M3-2 全做完」，A/B/C 三档已全部落地，不再等观察期。

---

## 四、改动文件（实际）

- `service/HiMateAssistant.java` — TOOL_GUIDE 加「禁止 sleep 轮询」（M3-2-C，L79-82）
  + CODING_GUIDE 加前端构建纪律（M3-2-A，L104-106）
- `tools/ShellTools.java` — 后台化：`backgroundJobs` 表 + `executeCommandBackground` + `checkJob`
  + `BackgroundJob` 内部类 + `evictOldJobsIfNeeded`（M3-2-B，+155 行）
- `tools/ShellToolsTest.java` — 新增 5 例后台化测试（M3-2-B）
- `docs/plans/2026-12-16-PLAN-LONG-COMMAND.md`（本文档）
- 未改：`eff-manage-fe/package.json`（查证后无增量参数可加，Vite 5 无 build cache 字段）

## 五、验收

- `mvn -q compile` 通过 ✅（exit 0）
- `mvn test -Dtest=ShellToolsTest` 31 例全绿 ✅（1 skipped 为既有 Windows 跳过）
- 一周后 `tool_call_stats` 中 `executeCommand` ≥30s 的调用数下降（待观察）
