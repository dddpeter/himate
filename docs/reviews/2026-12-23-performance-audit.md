# 2026-12-23 性能审计报告

> 审计范围：前端打包产物（dist 实测）+ 后端消息落库 / 记忆持久化 / 前端轮询链路
> 审计人：HiMate（performance-optimization 技能流程）
> 审计方法：技能清单逐项过 → `npm run build` 产物实测 → 疑点定位到代码路径 → SQLite 数据实测核实
> 证据分级：**实测**（有具体数字）/ **代码证据**（读源确认的调用链，未压测）/ **推断**（合理但未验证）
>
> **12-23 晚补充扫描**（技能清单全量过一遍，覆盖首轮未扫的面）：新增 §九～§十三，含 SQLite 查询计划实测、SSE 线程池、统计页聚合、前端渲染面复核、启动耗时。首轮 P0/P1/P2 结论不变。

## 结论

**有 2 个值得动手的真问题，1 个取舍项，其余热路径此前已做对。**

- P0 单条 assistant 消息落库 3.95MB —— 工具结果原文整段存库，与前端「600ms 全量覆盖推送」相乘，是当前最重的写放大源。
- P1 `AutoCompactingChatMemory` 每 `add()` 全量重写整个会话记忆文件 —— 工具循环回合按跳数放大写盘量。
- P2 两个独立 3s 轮询（活跃流 + 在场心跳）可合并；单用户影响小，多窗口放大。
- 主包 gzip 359KB 超技能预算 200KB，但桌面版本地加载，建议不动。

**补充扫描结论：SQLite 查询全部走索引（实测 <1ms），SSE 线程池有界且拒绝策略安全，前端无全量 store 订阅、无遗漏懒加载。新增 2 个低优先项：`memory_checkpoints.messages` 占库 49%（63MB，其中 DEGRADE 类 38.6MB）、SSE 池满时 CallerRunsPolicy 会把 LLM 流式回压到 Tomcat 线程。**

---

## 一、实测基线

### 前端构建产物

| 产物 | 原始大小 | gzip |
|---|---|---|
| `index-*.js`（唯一入口，index.html 只引它） | 1,271,728 B（1.21 MB） | 367,581 B（359 KB） |
| `index-*.css` | 239,030 B | 36,257 B（35 KB） |
| `dist/` 合计 | 12 MB | — |

动态分包（不进首屏，触发时才拉）：elk 1.5 MB、mermaid.core 688 KB、cynefin 657 KB、cytoscape 451 KB、pdf 365 KB、katex 262 KB、docx-preview 175 KB。

### 数据库

| 项 | 数值 |
|---|---|
| `himate.db` | 210.9 MB（备份 `himate.db.bak-legacy-backfill-20261216` 89.7 MB） |
| `messages` | 2,512 行，payload 合计 103,976,729 B（99.1 MB），单行最大 3,950,256 B（3.77 MB），均值 41,392 B |
| `llm_call_stats` | 16,278 行 |
| `tool_call_stats` | 14,641 行 |
| `memory_checkpoints` | 628 行 |
| `agent_turns` | 501 行 |

`messages` 索引：`idx_messages_session (session_id, timestamp)` —— 按会话取消息的排序已有覆盖，这点没问题。

---

## 二、P0 · 单条消息落库 3.77MB，工具结果未截断

**实测。** 最大单条 `messages.payload` = 3,950,256 B，位于会话 `1797568838359-0lo3yk`、消息 `1797577092080-ne9705`。拆解：

| 字段 | 体积 | 占比 |
|---|---|---|
| `toolCalls`（53 项） | 3,839,902 B | 97.2% |
| `timeline`（66 项） | 53,960 B | 1.4% |
| `thinking` | 48,409 B | 1.2% |
| `content` | 5,342 B | 0.1% |

`toolCalls[].output` 合计 3,570,834 B，其中两条就吃掉 90%：`recallHistory` 单条输出 **1,802,477 B**、`web_fetch` 单条输出 **1,779,316 B**，均为完整原文、无截断。

**代码证据（写放大链）**：

1. 前端 `pushView` → `persistAndSync`：本地落盘 800ms 合并、**服务端推送 600ms 合并**（`frontend/src/stores/chatStore.ts:462-476`）。`pushView` 只剥 `isStreaming`，`toolCalls` 原样保留。
2. `PUT /sessions/{id}/messages` → `SessionMessageStore.save`（`backend/.../memory/SessionMessageStore.java:55-80`）：事务内 `DELETE FROM messages WHERE session_id = ?` + 逐条 `INSERT OR REPLACE` —— **每次推送先清空该会话全部消息再逐行重插**，无单条大小上限、无字段级截断。
3. 读取侧 `GET /sessions/{id}/messages` 全量返回，无分页（同文件 `load`）。实测最大会话 22 条消息 / 10,545,689 B。

**影响**：流式一轮长工具链里 `toolCalls` 持续增长，每 600ms 就把「全会话消息」序列化一遍再 DELETE+INSERT 一遍；最坏单轮每 600ms 写 ≈10MB 级。切会话时再全量拉 10MB。这是库 210MB 里 99MB 的直接来源。

**建议修法**：落库前截断 `toolCalls[].output`——保留首尾各约 20KB + 「已截断，原始 N 字节」标记。

- 改前端 `pushView` 最小、见效最快；完整输出仍在模型侧记忆文件/检查点里，不丢信息（检查点 `recallHistory` 可检索）。
- 代价：跨端 hydrate 后「复制完整工具输出」只能拿到截断版。
- 建议再加后端兜底上限（单条 payload 超阈值则截断并记 warn），防其他客户端/渠道灌入超大消息。

---

## 三、P1 · 记忆持久化每跳全量重写

**代码证据 + 推断（写盘量未实测）。**

`AutoCompactingChatMemory.add()` 尾部无条件调 `persist()`（`backend/.../memory/AutoCompactingChatMemory.java:635`），`persist()` 把**整个会话消息数组**交给 `FileChatMemoryStore.updateMessages`，后者 `Files.writeString` 全量 JSON 到临时文件再 `ATOMIC_MOVE` 替换（`FileChatMemoryStore.java:77-100`）。共 6 处 `persist()` 调用点：460 / 635 / 712 / 839 / 880 / 1411 行。

推断影响：工具循环回合每跳一次 `add()`，35 跳 = 35 次全量重写一份持续变大的文件。对照实测最大会话消息体量 10.5MB，单个长回合的写盘量达百 MB 级。原子替换保证正确性（不会留半截 JSON），但成本随「跳数 × 会话体量」相乘。

与 P0 同源放大：P0 管的是库里副本，P1 管的是记忆文件，两者截断后都会一起瘦身。修 P0 后本项可自然缓解，暂不建议单独改（去抖写盘会引入崩溃丢数据的窗口，权衡不值）。

**顺带观察（低优先，可不动）**：`FileChatMemoryStore.evictIfNeeded`（142-148 行）遍历 HashMap 淘汰「首个非当前条目」，非 LRU——512 条上限下热点会话可能被踢出内存，下次访问回读磁盘。命中率影响有限。

---

## 四、P2 · 两个独立 3s 轮询

**代码证据。** `frontend/src/components/Chat/ChatWindow.tsx:235`（`refreshActiveStreams`）与 `:259`（`refreshPresence`）各挂一个 `setInterval(..., 3000)`，窗口内每 3s 打两次 HTTP。

其余轮询：`Sidebar.tsx:48` 与 `:956` 各 30s、`TurnProcess.tsx:47` 1s、`TodoCard.tsx:88` 1s、`ConfirmPanel.tsx:61` 3s + `:73` 1s。

建议：把活跃流与在场心跳合成一个 timer（同一 tick 内两次请求），或后端提供一个合并端点。单用户影响接近零，多窗口/多端同时开会线性放大，属「顺手可做」。

---

## 五、取舍项 · 主包 gzip 359KB

超技能预算（200KB gzip）约 1.8 倍。拆解后剩余大头是 `@xterm/xterm`（`TerminalPanel` 在 `ChatWindow.tsx:23` 静态引入、481 行渲染，未懒加载）与 `react-syntax-highlighter` 的 hljs 本体。

- xterm 改懒加载（点开终端面板才 `import()`）预计省 100–150KB（**推断**，未试改）。
- 但这是桌面版本地加载，359KB 的实际体感影响接近零。**建议不动**，收益撑不起改动。
- 已确认无需处理的：mermaid / pdfjs / docx-preview 全部走动态 `import()`；hljs 已用 `light` 入口 + 20 语言按需注册（`frontend/src/utils/highlighter.ts`）。

---

## 六、已做对的（本轮核实，不用碰）

- **store 全量订阅已清**：`MessageList` / `InputArea` 均改为逐字段 selector，4 个组件已用 `useShallow`。
- **长列表跳渲染**：`MessageItem.scss:19` `content-visibility: auto`，视口外消息跳过 layout/paint。
- **Markdown 渲染**：`MarkdownContent` 有 memo，`DiagramBlock` 的 mermaid 走单例懒加载 + `securityLevel:'strict'`。
- **消息查询索引**：`idx_messages_session (session_id, timestamp)` 覆盖「按会话 + 按时间排序」。
- **记忆写入安全**：临时文件 + 随机后缀 + `ATOMIC_MOVE`，并发写不互相踩。
- **展示水位口径**：`estimatedTokens()` 优先 `displayContextTokens`（778-786 行），与 12-19「占用 = 最后一跳真实 input」定案一致；`estimateTokens` 已明确标注仅展示兜底、禁止参与决策。
- **前端落盘防抖**：localStorage 800ms、服务端 600ms 合并且 `pushView` 剥流式态字段（避免历史消息挂秒级计时器）。

---

## 七、未验证项（如实说明）

- 未做真实压测：无 p95 响应时间、无 Lighthouse、无 DevTools Performance trace；本报告的性能判断以「代码路径 + 数据体量」为主，不是火焰图结论。
- 后端未采集 `EXPLAIN QUERY PLAN` 基线 —— SQLite 单机、表规模（万级）下索引已覆盖主要查询，未继续深挖。
- P1 单回合写盘量未实测（需在真实长回合采样磁盘 IO）；P0 的 600ms 全量覆盖成本为按体量推算，未计时。
- xterm 懒加载收益为推断，未实际改包对比。

---

## 八、优先级建议

| 优先级 | 项 | 动作 |
|---|---|---|
| P0 | toolCalls 输出落库截断 | 建议立即做，前端 `pushView` 一处改动 + 后端兜底 |
| P1 | 记忆每跳全量写盘 | 随 P0 自然缓解，不单独改 |
| P2 | 双 3s 轮询合并 | 顺手可做 |
| P3 | DEGRADE 检查点 38.6MB 全文落库 | 见 §九，建议截断或只存摘要 |
| P3 | SSE 池满 CallerRunsPolicy 回压 Tomcat | 见 §十，单用户不触发，多端同时流式才需关注 |
| — | 主包 359KB | 建议不动 |

---

## 九、P3 · `memory_checkpoints` 占库 49%，DEGRADE 类全文落库

**实测。** `dbstat` 按表统计：`memory_checkpoints` 72.1MB（49%）、`messages` 50.5MB（34%）、其余表合计 <3MB。库文件 128.9MB，另有 704 页（2.8MB）freelist 可用 `VACUUM` 回收。

`memory_checkpoints.messages` 列合计 63.3MB / 674 行，按 kind 分布：

| kind | 行数 | messages 体量 | 说明 |
|---|---|---|---|
| DEGRADE | 63 | **38.6MB** | 压缩失败降级，原文整段存档 |
| COMPACT | 118 | 22.3MB | 正常压缩前原文归档 |
| HARD_TRIM | 465 | 2.5MB | 硬裁剪 |
| COMPACT_FAIL | 28 | 0 | 失败诊断，无原文 |

DEGRADE 是「LLM 摘要失败 → 机械兜底」路径的副产物：兜底摘要本身只有几百字，但归档时把**被折原文全量**存进了 `messages` 列。这些原文在 §二 P0 截断后仍会以完整形态进检查点。

查询计划已走覆盖索引（`idx_memory_checkpoints_session (session_id, seq)`），读路径没问题——这是**纯存储体量**问题，不是查询慢。

**建议**：DEGRADE 类检查点 `messages` 列只存每条消息前 N 字符（如 2KB）+ 总长度标记；COMPACT 类同理。`recallHistory` 回溯时拿到截断版 + 「原文已归档于会话记忆文件」指引即可。改动点在 `MemoryCheckpointStore` 写入处，单点。

---

## 十、P3 · SSE 线程池满时 CallerRunsPolicy 回压到 Tomcat

**代码证据。** `HiMateController.java:47-56`：`ThreadPoolExecutor(4, 32, 60s, LinkedBlockingQueue(64), CallerRunsPolicy)`。

- 池满（32 线程 + 64 排队 = 96 并发流）时，新请求由 **Tomcat 工作线程自己跑** `service.chatStream`，该线程在整轮 LLM 流式期间被占住。
- 单用户桌面版（并发流 ≤ 个位数）永远触发不到。多端/多窗口同时开流、或 A2A 协作批量下发时才可能碰到。
- 拒绝策略选 CallerRuns 而非 Abort 是对的（丢请求比慢更糟），但缺少**可观测性**：池满时无日志、无指标，触发时静默。

**建议**：加一个 `ThreadPoolExecutor` 子类覆写 `beforeExecute`，当 `getActiveCount() >= getMaximumPoolSize()` 时打一条 warn（限频）。不改策略，只补观测。

---

## 十一、已核实无问题（补充扫描）

| 检查项 | 结论 | 证据 |
|---|---|---|
| SQLite 查询计划 | 全部走索引 | `EXPLAIN QUERY PLAN` 实测：`llm_call_stats` 走 `idx_llm_stats_ts`、`tool_call_stats` 走覆盖索引、`messages` 走 `idx_messages_session`、`memory_checkpoints` 走覆盖索引 |
| 统计页聚合耗时 | <1ms | 30 天全量聚合 0.2–0.7ms，P95 排序 0.2–0.3ms（1.6 万行） |
| WAL 模式 | 已开 | `journal_mode=wal`，`busy_timeout=5000` |
| 前端 store 订阅 | 无全量订阅 | `useChatStore()` 零命中（3 处均为注释） |
| 前端懒加载 | 重依赖全拆 | mermaid / pdfjs / docx-preview / elk / katex / cytoscape 均动态 `import()` |
| 前端长列表 | 已跳渲染 | `content-visibility: auto` |
| 定时器 | 无泄漏 | 9 处 `setInterval` 均在 `useEffect` cleanup 清理 |
| 后端线程池 | 全部有界 | 15 处线程池均为固定大小或虚拟线程，无 `newCachedThreadPool` |
| 后端缓存 | 无无界缓存 | `ConcurrentHashMap` 用法均为注册表/映射，非数据缓存 |
| 响应压缩 | 未开启 | 见 §十二 |

---

## 十二、未开启项（低优先，记录备查）

- **HTTP 响应压缩未开启**：`server.compression.enabled` 未配置。桌面版本地回环，压缩收益为零；局域网模式下 10MB 消息全量拉取可受益。建议局域网模式开启，桌面版不动。
- **静态资源缓存头未配置**：`WebMvcConfig.addResourceHandlers("/files/**")` 未设 `setCachePeriod`。桌面版无影响；局域网/公网部署时产物图重复拉取。
- **前端无 Web Worker / `scheduler.yield`**：当前无主线程长任务证据，不加。

---

## 十三、首轮未验证项的补充结论

| 首轮未验证项 | 本轮状态 |
|---|---|
| 后端未采集 `EXPLAIN QUERY PLAN` 基线 | **已补**：§十一，全部走索引 |
| 无 p95 响应时间 | **部分补**：统计页聚合 <1ms；SSE 首包 / 消息拉取 p95 仍未测（需真实压测） |
| P1 单回合写盘量未实测 | 仍未测，维持「随 P0 缓解」判断 |
| xterm 懒加载收益 | 仍为推断 |
