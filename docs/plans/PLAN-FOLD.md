# PLAN-FOLD：压缩机制吸收 billion-context 增量折叠算法

> 2026-12 定稿。来源：对 D:\Downloads\billion-context-master（billion-context / acp-kernel，MIT）的调查与论文《Model-Driven Incremental Hierarchical Compression》。
> 目标：根治「压缩上下文经常超时」。

## 根因（已核实）

现役 `AutoCompactingChatMemory.doCompact` 把摘要区 `[oldFrom, keepFrom)` **整块**重打，且摘要输入含上一轮摘要消息（SUMMARY_PROMPT 的「合并已有摘要」条款）→ 输入随会话单调膨胀 → 166 条×5 块、120s 全超时的事故数学。BC 论文称之为「阈值触发一次性重写」，信息保留率 ρ^k 复利衰减；其 fold 布局输出中位 185 token（97.5% ≤2K）、块终身只压一次，从结构上不会大输入。

## 设计要点（BC 算法 → himate 落法）

1. **窗口布局**：`[system, 块1..块n, (钉住的首条用户消息), 保留区原文]`。块 = AiMessage，头部标记 `【折叠摘要 #seq】覆盖约 N tok，原文=检查点 #seq`。块状态从消息列表本身推导（扫描头部标记），零 schema 改动、零迁移；旧格式单条 `SUMMARY_HEAD` 大摘要识别为 legacy 块，新折叠范围从其后起算——不重摘要、无需迁移。
2. **双门触发**（或）：主门·增长门 = 未折叠增量 ≥ `gate = min(20_000, threshold×0.5)`（新配置 `agent.memory.fold.growth-gate-tokens`，≤0 用自动值）；兜底·窗口压力 = 现有阈值线（contextWindow×0.6）与条数线照旧。
3. **折叠执行**：范围 = `[最后一块之后, keepFrom)`，只摘要增量 → 新块插到块序列尾部 → CAS 写回 → 原文归档 KIND_COMPACT 检查点。流式摘要/并行分块/退避/叫停让路/互斥全部保留。
4. **增量即防抖**：`lastSummarizedRegionTokens` 删除；增量 < `MIN_SUMMARY_REGION_TOKENS`(500) 跳过。
5. **输出上限自适应**：`clamp(增量tok/4, 400, 3000)` 字（BC 实测 ~1/8 保留率 ×2 余量），替换写死 600 字；SUMMARY_PROMPT 删「合并已有摘要」条款，改 FOLD_PROMPT。
6. **首条用户消息钉住**（BC wire 契约，Anthropic 协议必需）：折叠范围含首条 UserMessage 时逐字保留，块摘要锚在其前。
7. **tier-2 合并**：块数 ≥ 8 或块总量 ≥ 6K tok 时，把块文本（小输入）蒸馏成一条 tier-2 块，被吞块归档（阶段 2）。

## 步骤

### 阶段 1：增量折叠核心（约 4-6 小时）
1. `AutoCompactingChatMemory.java`：块标记/扫描、增长门、`doCompact` 改折叠范围、删 `lastSummarizedRegionTokens` 与 `isOnlyOldSummaries`、FOLD_PROMPT、构造器加重叠门参数（5 参旧构造保留委托，测试零破坏）
2. `AssistantRegistry.java`：接 `agent.memory.fold.growth-gate-tokens` 配置（照 `compact-threshold-tokens` 现有写法）
3. `AutoCompactingChatMemoryTest.java` 更新（约 15 处窗口形状断言改块模型）+ 新增测试：增量性、块累积不变、增长门触发、首条消息钉住、老格式兼容、自适应输出上限
4. 验证：`cd backend && mvn -q compile`；`mvn test -Dtest='AutoCompactingChatMemoryTest' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`（Java 25 另加 `-Dnet.bytebuddy.experimental=true`）
5. 提交：`feat(memory): 压缩改增量折叠，单次摘要只吃增量根治超时`

### 阶段 2：tier-2 合并 + 消息钉住收尾（约 2 小时）
1. 块数/token 双阈值触发合并，蒸馏输入=块文本拼接（小），被吞块走 `archive()`，合并后钉住消息保留
2. 测试：8 块触发合并、合并后头部只剩 tier-2 块 + 后续新块、recallHistory 可检索被吞块
3. 提交：`feat(memory): 折叠块 tier-2 合并`

### 阶段 3：文档与收尾（约 1 小时）
1. `README.md` 会话管理行、`ARCHITECTURE.md` 压缩段落、env 项说明
2. 提交前 `bash backend/devtest.sh`
3. 提交：`docs(memory): 增量折叠机制文档同步`

### 阶段 4（可选，默认不做）：模型自主压缩工具
BC 完整形态（compress/decompress/search_context/acp_status 四工具 + nudge 注入）。改动面大，阶段 1+2 已根治超时并拿到主要收益（BC 论文自证：静默对照组仅靠 doctrine+标记复现大部分重读下降）。需要时另开计划。

## 验证闭环

- 编码中：单类测试（~14s 级）；提交前 `bash backend/devtest.sh`（~15s 级）
- 超时根因的直接证据：新增测试断言「连续触发压缩时，第 N 次 prompt 不含第 N-1 次已折叠内容且字符量 ≈ 增量」——绿了才算实证消除

## 风险

1. 测试基线成批变更（窗口形状断言改块模型）——逐个改不批量替换
2. 折叠更频繁（增长门早于 60% 阈值）：LLM 调用次数变多但每次小；60s 成功冷却钳制，超预期调大 gate
3. 多块对模型可见性：块头带序号与 recallHistory 指引，测试覆盖
4. 并行开发：动手前后 `git status`，只提交自己 diff，快拆快提
5. 回滚：改动集中一个主文件 + 一个测试文件 + Registry 一处，单 commit revert 即回旧机制

## 进度回填（2026-12-09 深夜）

- 阶段 1 代码与测试全部完成：doFold 增量折叠、增长门双触发、FOLD_PROMPT、自适应 charLimit、checkpoint 归档；`mvn -q compile` 绿（Checkstyle 0 违规）；AssistantRegistry 已接 `agent.memory.fold.growth-gate-tokens`
- 设计调整：放弃 BC 逐字钉首条用户消息（keepFromFor 恒钳到当前回合 UserMessage，窗口恒含 user 消息，Anthropic 协议已满足），仅注释说明；设计要点 1/6 中「钉住」条目按此理解
- 测试 46/46 全绿（含超时根因直接证据用例「连续折叠时第二次摘要只吃增量_旧块不重压」）。两个测试坑记录在案：① 字符串版 fixture 默认 `profile.setStreaming(false)`，摘要走同步 FakeSummaryModel，断言须读 `model().prompts` 而非 `streaming().prompts`；② 大种子+低阈值时窗口门每次 add 连环触发多折一轮块——用 20 万阈值让折后窗口 < 阈值、第二次折叠由增长门单独触发
- 增量语义勘正：折叠范围 = [上一块尾, keepFrom)——滑出保留区尚未折过的原文；U2-新在保留区内不参与折叠（原断言「含 U2-新」语义错误已改）
- 阶段 3 文档同步完成：README（功能表「会话管理」行 + env 表新增 `agent.memory.fold.growth-gate-tokens` 行）、ARCHITECTURE 5.6（改「增量折叠」语义 + 增长门 + 事故数学反证）、application.yml（fold.growth-gate-tokens 默认 0 + AGENT_MEMORY_FOLD_GATE env 项）；`.env.example` 被 ShellGuard 敏感文件拦截未写（AGENT_MEMORY_FOLD_GATE 条目待师兄放行或手加，不影响功能）
- 阶段 2 tier-2 合并**挂起**（师兄 2026-12-09 定）：急症已除，防块序列无限增长属慢性病；触发条件——日志见某会话折叠块数 > 10 或块总量 > 3 万 tok 再动刀，届时蒸馏输入是块文本拼接（小输入，约 1 小时）
- 尚未提交；待三笔分主题提交：feat(memory) 折叠主体 / fix(backend) 预览路径 Windows 绝对路径 / docs(memory) 文档同步

## 不做什么

- 不动：占位降级、硬裁、sanitize、normalizeToolIds、MemoryCheckpointStore、recallHistory、SSE notice、前端
- 不做：BC 的 proxy/宿主层/工具注入完整版
- 不加：SQLite 新表、新依赖
