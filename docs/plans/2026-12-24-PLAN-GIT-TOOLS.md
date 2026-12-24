# PLAN: Git 工程能力（变更查看 + 安全提交推送）

- **日期**：2026-12-24
- **状态**：设计已定案（2026-12-24），未动代码
- **一句话**：给模型一套结构化 git 工具（看变更、看 diff、提交、推送），把「拼 shell + 靠自觉守纪律」换成「有类型参数 + 有安全闸」；核心创新是**隔离索引提交**，让并行会话提交互不污染暂存区。

---

## 零、为什么现在做（痛点有据，不是想当然）

| 痛点 | 证据 |
|---|---|
| 没有 git 工具，全靠裸 shell | `backend/src/main/java/**` 全量 grep `@Tool`：19 个工具，0 个 git 相关；git 只能走 `executeCommand` |
| 并行会话提交会污染别人的暂存区 | 项目记忆已实证踩坑：**曾把 12 个别人的文件混进一个主题修复 commit**，事后靠 `git reset --soft` + `restore --staged` 抢救 |
| 纪律靠模型自觉，无代码级保障 | AGENTS.md 写了「提交前先看 `git status --short`」「用 `git commit -F msg -- <files>`」，但这是文档约束，模型一轮疏忽就破 |
| `git diff` 会爆上下文 | README 已声明 read_file 单次 10 万字符上限；diff 无专用截断，全量 diff 大改动轻松几十万字符 |
| push 走代理易超时 | `docs/plans/2026-12-16-PLAN-LONG-COMMAND.md` 量测：`git push`（走代理）1 次 120s 超时；`executeCommand` 硬上限就是 120s |

---

## 一、现状调查（可复用的地基，不重复造）

### 1.1 工具注册机制

`service/AssistantRegistry.java:1007 builtinToolsFor(Family)`：CHAT / RESEARCH 两族各有一份内置工具清单，`tools.add(xxx)` 即注册。条件是 `@Tool` 注解的方法名=运行时工具名（**AGENTS.md 实证坑**：写 snake_case 会导致 SSE 事件永不推送）。

→ Git 工具按同款 `tools.add(gitTools)` 接入，两族都挂。

### 1.2 三层安全门（现成，直接复用）

| 层 | 实现 | 位置 |
|---|---|---|
| 第一层 总闸 | `ShellProperties.allowed`，false 时工具不注册 | `tools/ShellProperties.java` |
| 第二层 运行模式 | `off` / `auto`，界面可切，存 SQLite | `tools/ShellSettings.java` |
| 第三层 黑名单 | `ShellGuard`，30+ 条正则（不可逆破坏/系统控制/反弹 shell） | `tools/ShellGuard.java` |
| 允许目录 | `ShellSettings.resolveCwd(raw, sessionId)` → 校验 realpath 落在允许列表∪项目目录内 | `tools/ShellSettings.java:268` |
| 会话项目目录 | `defaultCwd(sessionId)` → 归属项目的会话默认落到项目主目录 | 同上 `:204` |

### 1.3 确认交互（现成，直接复用）

`ShellConfirmService`：工具线程 `await()` 阻塞 → 前端 `ConfirmPanel` 浮卡（支持多确认翻页、3s 对账兜底、SSE 丢失可恢复）→ 用户拍板或 120s 超时自动拒绝。

已具备两个省摩擦机制：**会话级 grantKey**（同类操作放行一次后同会话免重复）、**回合通行证**（「本轮全部放行」）。

### 1.4 只读档门

`ChatModeService.readOnly(sessionId)`：ask/plan 档下写类工具拒。`FileTools.chatModeDenial()` 是现成范式（读类不过门，写类统一入口拦）。

### 1.5 前端 diff 渲染（部分复用）

`components/Chat/ToolCallParts.tsx:56 EditDiff`：红绿逐行渲染，**但从工具 input 解析 `old_text`/`new_text`**（只认 editFile/editFileBatch）。git diff 是从 **output** 解析 unified diff，语义不同，需新增分支。

`ToolCallParts.tsx:78 CollapsibleIO`：长短文本折叠，可作 M1 兜底（零前端改动）。

### 1.6 子进程基础

`ShellTools.run()` + `SubprocessEnv`（完整用户环境装配，Windows 含注册表合并）+ `ShellLocator`（shell 探测）。仓库无 jgit 依赖，本机 git 2.53.0。

---

## 二、关键机制实测（不是推论，下面每条都跑过）

### 2.1 为什么不能用 `git commit -- <paths>`

| 结论 | 实验 |
|---|---|
| ✅ 不带走别人已 staged 的文件 | `a.txt` 我的改动 + `c.txt` 别人已 staged → `git commit -F msg -- a.txt` 后 `c.txt` 仍是 `M ` |
| ❌ **连带提交该路径下未暂存的改动** | `a.txt` 暂存 a2、工作区又加 a3 → pathspec 提交后 `git diff` 为空，**a3 被一起提交了**。无法表达「只提交我 stage 的那部分」 |
| ❌ untracked 新文件直接报错 | `error: 路径规格 'new.txt' 未匹配任何 Git 已知文件` |

→ 结论：pathspec 提交能做「文件级隔离」，但做不到「内容级精确」，且新文件不可用。

### 2.2 隔离索引（采纳方案，端到端跑通）

```
GIT_INDEX_FILE=<tmp> git read-tree HEAD          # 临时索引 = HEAD 快照
GIT_INDEX_FILE=<tmp> git add -- <paths>          # 只加我指定的（untracked 也行）
GIT_INDEX_FILE=<tmp> git commit -F msg           # 提交只含我的改动
# 还原真实索引：
#   原有文件 → git update-index --cacheinfo <原mode>,<原blob>,<path>
#   新建文件 → git update-index --add --cacheinfo 100644,<提交后blob>,<path>
```

**实测场景**（我的 a.txt 改动 + 新文件 new.txt；别人的 c.txt 已 staged、a.txt 也 stage 过一版）：

| 校验点 | 结果 |
|---|---|
| 提交内容 | 只有 `a.txt` + `new.txt` ✅ |
| 别人的 c.txt 暂存 | 提交后仍 `M ` 完好 ✅ |
| a.txt 的 index 还原 | `git rev-parse :a.txt` == 快照 blob（逐字节相等）✅ |
| 新文件还原 | 变干净已跟踪，不再 `D ` + `??` 双行 ✅ |
| 最终 status | `MM a.txt`（别人版本在 index，我的改动在工作区）+ `M  c.txt` ✅ |

关键细节：**提交前必须先快照**每个 pathspec 文件在真实索引里的 `mode` + `blob`，提交后按快照还原——不能简单 `git reset -- <paths>`（会把别人 stage 的版本一起丢掉）。

---

## 三、方案设计

### 3.1 定位（先说不是什么）

- **不替换 `executeCommand`**。git 高级操作（rebase / stash / bisect / 子模块）仍走 shell，黑名单照旧兜底。
- **不引入 JGit**。理由：仓库已有 `SubprocessEnv` 完整子进程基础；JGit 与用户的 git 配置（hooks、签名、CRLF、LFS）行为不一致，排障成本高；本机 git 2.53 可用，缺失时工具自报不可用即可。
- **提供 `gitStage`，但 `add` 不再隐含在 commit 里**（定案 2026-12-24 第 3 条修订）。两种提交通道并存，见 3.2.1。
- **不新增 Git 专属配置开关**（定案 2026-12-24）。工具默认启用，不提供 `agent.git.allowed` 之类的新配置项，也不做设置面板开关——避免「装了不用、用了不知为何不生效」的排查成本。
- **push 不拦截**（定案 2026-12-24 第 2 条）：`gitPush` 不弹确认卡、不走只读档门，与读类工具同级。

### 3.2 工具集（6 个）

| 工具 | 类型 | 签名要点 | 输出 |
|---|---|---|---|
| `gitStatus` | 读 | `path?` `pathspec?` `include_untracked?` | 结构化摘要：分支、upstream、ahead/behind、staged/unstaged/untracked 三组逐文件一行、`porcelain=v2` 解析 |
| `gitDiff` | 读 | `scope`(staged/unstaged/all) `pathspec?` `stat_only?` `max_lines?`(默认 400) | unified diff；超限自动降级为 stat 摘要 + 提示缩小 pathspec |
| `gitLog` | 读 | `limit?`(默认 10) `pathspec?` `since?` | 紧凑 oneline（防 `ToolRepetitionGuard` 记录的空输出事故：`git log --since` 拼错恒空） |
| `gitStage` | 写·**免确认** | `paths`(必填) | 回执：已暂存文件清单 + 暂存区总览。**只 stage 不提交** |
| `gitCommit` | 写·确认 | `message`(必填) `paths?`（见 3.2.1） | 回执：commit hash + 文件清单 + 统计 + 纪律提示 |
| `gitPush` | 写·**免确认** | `remote?`(默认 origin) `branch?` `set_upstream?` | 回执：推送范围、ahead 数；**独立超时 300s**（走代理实测 120s 不够） |

`gitStatus` / `gitDiff` / `gitLog` / `gitStage` / `gitPush` 是**不弹卡的**——走允许目录校验与仓库校验，但不走确认卡、不走只读档门。**只有 `gitCommit` 弹确认**（它是唯一产生提交历史、需要人看一眼提交信息与文件清单的动作）。

`gitStage` 免确认的理由：只动本地索引、`git reset` 一条命令可撤、不碰远端、不产生历史。且它与 `gitCommit` 组成「先挑再提」流程，两步都弹卡等于双倍摩擦。**但敏感文件拦截照旧生效**（见下表）。

**总闸口径（定案：默认 true，不新增配置项）**：GitTools 跟随现有 `ShellSettings.enabled()`（本地工具总闸），不引入独立开关。`enabled()=false` 时 6 个工具全不注册，与 `FileTools.gate()` 同款语义。

#### 3.2.1 双提交通道（`gitStage` 引入后的核心语义）

| 通道 | 触发 | 内部实现 | 适用场景 |
|---|---|---|---|
| **A. paths 直提**（默认） | `gitCommit(paths=[...])` | 隔离索引：`GIT_INDEX_FILE` 临时索引 `read-tree HEAD` + `add --paths` + `commit`，提交后按快照还原真实索引 | 模型自己改完直接提交，一步到位。**不污染真实暂存区**（实测：用户已 stage 的 a.txt 逐字节保住） |
| **B. 暂存区提交** | `gitCommit()`（不带 paths） | 原生 `git commit -F msg`，提交当前真实暂存区 | 用户/模型先 `gitStage` 精细挑选，再一起提交。**尊重 `gitStage` 的挑选结果** |

**为什么不合并成一个**：`gitStage` 的语义就是「我挑哪些进暂存区」。如果 `gitCommit` 永远用隔离索引覆盖真实索引，`gitStage` 就白做了。两个通道各自语义清晰，模型按上文二选一。

**空暂存区保护**（实测场景 D）：通道 B 在暂存区为空时原生 `git commit` 会失败并打印用法。工具层先 `git diff --cached --quiet` 预检，为空直接返回「暂存区为空，请先用 gitStage 或传 paths」，不让模型面对 git 的英文用法提示。

### 3.3 安全闸（复用现有，不新造）

| 闸门 | 措施 |
|---|---|
| 总闸 | **不新增配置项**（定案）：跟随现有 `ShellSettings.enabled()`。`enabled()=false` 时 6 个工具全不注册，与 `FileTools.gate()` 同款语义 |
| 仓库校验 | 先 `git rev-parse --show-toplevel`，把 **toplevel** 作 cwd（防在 `/` 下扫全盘）；非仓库直接拒绝 |
| 允许目录 | 复用 `settings.resolveCwd(path, sessionId)` |
| 只读档 | ask/plan 档下 `gitStage` / `gitCommit` 拒（复用 `ChatModeService`）。`gitPush` 定案不拦，但它依赖已有提交，只读档下无可推送内容，实际无作用面 |
| 确认 | **仅 `gitCommit` 弹卡**，`kind="git_commit"`，描述列文件清单 + 提交信息首行 + 目标分支。`gitStage` / `gitPush` 固定案免确认 |
| 敏感文件 | `paths` 命中 `FileTools.SENSITIVE`（`.env` / `*.pem` / `*.key` / `id_rsa` / `*credentials*` / `*secret*`）→ **硬拒**并说明原因，不给放行入口。**`gitStage` 同样拦**（stage 也是把敏感文件往历史里送的第一步） |
| 大文件 | 单文件 >5MB 或二进制 → 硬拒（`gitStage` 与 `gitCommit` 都检查） |
| 空提交 | 通道 A 的 `paths` 为空按通道 B 处理；通道 B 用 `git diff --cached --quiet` 预检，为空直接拒绝（见 3.2.1） |
| 并发锁 | 按 toplevel 加 `ReentrantLock`，**覆盖 `gitStage` 与 `gitCommit`**（两者都直接读写真实索引），第二个调用报「仓库正在被另一会话操作」，避免 `index.lock` 打架。`gitPush` 不持锁（不碰索引） |
| 危险动作 | `--force` / `--hard` / `--amend` 不进参数面（只做普通暂存/提交/推送），要这些走 shell 老路 |

### 3.4 提交信息纪律（软提示，不硬拦）

AGENTS.md 要求：中文 conventional commits、标题 ≤40 字、body 只写根因/影响/取舍。

**不做硬校验**：英文 commit 或非常规场景会误伤。做法是**回执里带提示**——标题超 40 字、body 含「改了哪个字段/加了几行」这类 diff 可读信息时，在工具回执末尾附一句「提交信息可精简：AGENTS.md 建议标题 ≤40 字，body 只写根因与取舍」，让模型下一轮自己修。这类软反馈不阻断提交。

### 3.5 UI

- **M1 零前端改动**：git 工具结果走现有 `CollapsibleIO` 折叠展示。
- **M2 新增 `GitDiffView`**：识别 `gitDiff` 输出，按 `@@` hunk 解析 → 红绿渲染。与现有 `EditDiff`（解析 input 的 old/new）是两条分支，同在 `ToolCallParts.tsx`。
- **不做设置面板**（定案）：不新增开关，`SettingsShellTab.tsx` 不动。
- 确认卡复用 `ConfirmPanel`，不新增组件。

---

## 四、分期与验证方式

| 期 | 内容 | 人日 | 验证方式 |
|---|---|---|---|
| **M1** | `gitStatus` / `gitDiff` / `gitLog` + 仓库校验 | 1.5 | 单测：临时仓库 fixture 断言 status/diff 输出结构、超限降级、非仓库拒绝 |
| **M2** | `gitStage` + `gitCommit`（双通道 + 隔离索引 + 快照还原 + 敏感拦截 + 确认卡 + 并发锁） | 2.0 | **核心单测**：①并行污染场景——别人 staged 内容提交后逐字节比对索引 blob 未被改动；②通道 A 不破坏用户已 stage 的挑选项；③通道 B 尊重暂存区；④空暂存区拒绝；⑤并发锁两线程断言一个失败 |
| **M3** | `gitPush`（免确认 + 后台任务 + 300s 超时）+ `GitDiffView` | 1.0 | push 用本地 bare 仓库当 remote 测；确认卡「不该弹」用断言 pending 列表为空验证 |
| **M4** | README/ARCHITECTURE 同步（无 UI 改动） | 0.25 | 文档段落更新 |

**合计 4.75 人日**

每期收口：`cd backend && JAVA_HOME=/data/devsoft/jdk-21.0.12.1+1 mvn -q compile` + `mvn test -Dtest='GitToolsTest' -DargLine=-Djava.io.tmpdir=backend/target`；M3 前端加 `npx tsc -b --noEmit`。

---

## 五、已知边界与未验证项

| 项 | 状态 |
|---|---|
| worktree / submodule 下的隔离索引 | **未测**，M3 补测。`rev-parse --show-toplevel` 在 worktree 返回 worktree 根，`GIT_INDEX_FILE` 需与 `--git-dir` 配合 |
| 提交触发用户 pre-commit hook（含签名） | **未测**。隔离索引不影响 hooks 执行，但 hook 里操作暂存区的行为需回归 |
| 同一文件被两会话同时提交 | 全局锁只保证不撞 `index.lock`，语义冲突仍需人工判断——这是并行开发固有代价，不试图自动化 |
| 原生命令行 `git add && git commit` 的老路 | **不关闭**。工具是「快路」不是「唯一路」，模型仍可能走 shell；纪律兜底仍靠 AGENTS.md |
| `git push` 走代理耗时 | M3 用后台任务机制（参考 `executeCommandBackground`），但 300s 是估值，需实测一次真实代理 push 校准 |

---

## 六、定案（Peter 2026-12-24 决策，已落实进上文设计）

| # | 决策 | 对设计的影响 |
|---|---|---|
| 1 | **默认 `true`，不新增配置项** | 无 `agent.git.allowed`；GitTools 跟随现有 `ShellSettings.enabled()` 总闸。`AssistantRegistry.builtinToolsFor()` 无条件 `tools.add(gitTools)`，与 `fileTools` 同款 |
| 2 | **push 允许即放行，不拦截** | `gitPush` 不弹确认卡、不走只读档门。工具集里它与读类同级，仅走仓库/允许目录校验 |
| 3 | **增加 stage 功能** | 新增 `gitStage`（免确认、持并发锁）；`gitCommit` 因此变成双通道（3.2.1）：带 `paths` 走隔离索引，不带 `paths` 走真实暂存区 |
| 4 | **不做「本回合改动」区分** | `gitStatus` 不标注哪些文件是本回合工具写过的。理由：需 `FileTools` 增回合级写入集合（跨类耦合），收益不抵改动面 |
| 5 | **不设独立开关** | 无 `agent.git.push-allowed`、无 Git 专属配置项；设置面板不动 |

**由此产生的取舍（已确认接受）**：

- 总闸跟 shell 走 → 用户关掉「本地工具」时 git 工具一起消失。git 操作本就属本地工具范畴。
- push 无确认 → 推送是「已提交内容的搬运」，不留历史、不改工作区；用户若不希望自动推送，靠 prompt 层约定（skill/AGENTS.md）约束，不靠代码闸。
- 双通道增加认知成本 → 已在工具 description 里写明「要精细挑选用 gitStage + 不带 paths 的 gitCommit；一次改完直接提用带 paths 的 gitCommit」，模型按此二选一。
- 通道 A 与 `gitStage` 并存 → 用户先 stage 再传 paths 提交时，已 stage 的内容**不会被带走**（实测验证：a.txt 的 staged 快照逐字节保住）。这是正确语义但需在 description 里讲明，否则模型会以为「stage 了就会被提交」。

