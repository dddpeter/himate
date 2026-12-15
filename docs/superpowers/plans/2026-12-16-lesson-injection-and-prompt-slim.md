# 编程能力与执行效率提升——教训注入修复 + 出站请求瘦身 实现计划

> **面向 AI 代理的工作者：** 必需子技能：使用 subagent-driven-development（推荐）或 executing-plans 逐任务实现此计划。步骤使用复选框（`- [ ]`）语法来跟踪进度。

**目标：** 修复教训注入链路的截断 bug（指针行永远进不了 prompt），并把每轮出站请求的平均输入从实测 102K 降下来。

**架构：** ①教训注入：修 `ProjectDocsReader.clamp` 的纯头部截断为「保头+保尾」，并把已采纳教训正文以独立段落注入（不再依赖 AGENTS.md 指针行的间接可达性）。②出站瘦身：先在 `McpFirstToolProvider.provideTools` 加 schema 字符量遥测量化各 MCP server 占比，再按预算裁剪低价值工具 schema。

**技术栈：** Spring Boot 3.4 + LangChain4j 1.18（ChatRequestTransformer / ToolProvider 扩展点）+ JUnit 5

**规格：** 本计划自包含（评估结论见文末附录 A）；背景参照 `docs/plans/PLAN-LESSON-PIPELINE.md`（阶段 1-3 已实施）。

## 全局约束

- Java 21、checkstyle 随 mvn compile 自动校验（LineLength ≤120）
- 后端单测必须带 `-DargLine=-Djava.io.tmpdir=/works/workspace/ai/himate/backend/target`
- commit 零门禁；中文 conventional commits；标题 ≤40 字；body ≤5 行只写根因/影响/取舍
- 注入类改动失败一律降级不阻断聊天（对齐 ProjectDocsReader 既有 catch-debug 语义）
- 涉及 prompt 的行为改动必须可在日志取证（现有 log.debug 粒度不删）

## 审查重点（Review Focus）

1. AGENTS.md 恰好卡在 8000 字符边界附近增长——截断后指针行必须仍然可见（保尾）。
2. 教训正文含代码块/超长行——注入段落必须整体限幅，单条教训超限截断但不影响其余条目。
3. 会话未归属任何项目——所有新注入路径返回空串，不出 NPE 不出空 section。
4. MCP 工具被裁剪后模型调用被裁工具——降级必须可配置开关，默认保守（只遥测不裁剪）。
5. lessons 正文文件被用户手工删改——读取失败静默跳过该条，不影响其余教训注入。

---

### 任务 1：ProjectDocsReader 截断策略修复（保头+保尾）

**文件：**
- 修改：`backend/src/main/java/top/dddpeter/himate/project/ProjectDocsReader.java`（clamp 方法，约 L100）
- 测试：`backend/src/test/java/top/dddpeter/himate/project/ProjectDocsReaderTest.java`（不存在则新建）

- [ ] **步骤 1：编写失败的测试**

```java
@Test
void 长文档截断保留头部与尾部指针区() {
    // 12000 字符输入（头 8000 是约定正文、尾是教训指针行）
    String tail = "\n- 教训: docs/lessons/2026-12-xxx.md（含踩坑与正确做法，按需读取）";
    String raw = "A".repeat(12000 - tail.length()) + tail;
    String clamped = ProjectDocsReader.clampForTest(raw, 8000);
    // 头部约定正文保留（前 6000 字符原样）
    assertEquals("A".repeat(6000), clamped.substring(0, 6000));
    // 尾部指针行保留（教训可达性的生命线）
    assertTrue(clamped.endsWith("按需读取）"), "截断必须保留尾部: " + clamped.substring(clamped.length() - 80));
    // 总长不超限（省略标记计入）
    assertTrue(clamped.length() <= 8000 + 40);
}
```

`clampForTest` 为包可见静态委托，生产方法保持私有签名不变。

- [ ] **步骤 2：运行测试验证失败**

运行：`cd backend && mvn test -Dtest='ProjectDocsReaderTest' -DargLine=-Djava.io.tmpdir=/works/workspace/ai/himate/backend/target`
预期：FAIL——现行 `substring(0, maxChars)` 丢失尾部。

- [ ] **步骤 3：实现保头保尾截断**

签名 `static String clampForTest(String s, int maxChars)` 委托生产逻辑；算法：`s.length() <= max` 原样返回；否则保留头 `max*3/4` + `\n…（中段省略 N 字符）…\n` + 尾 `max/4`（尾部按整行边界对齐，防止指针行腰斩）。

- [ ] **步骤 4：运行测试验证通过**

同步骤 2 命令，预期 PASS。

- [ ] **步骤 5：Commit**

```bash
git add backend/src/main/java/top/dddpeter/himate/project/ProjectDocsReader.java backend/src/test/java/top/dddpeter/himate/project/ProjectDocsReaderTest.java
git commit -m "fix(project): 项目文档截断改保头保尾——AGENTS.md 超限后教训指针行不再丢失"
```

---

### 任务 2：已采纳教训正文独立注入

**文件：**
- 修改：`backend/src/main/java/top/dddpeter/himate/project/ProjectDocsReader.java`（新增 lessons 段落读取）
- 修改：`backend/src/main/java/top/dddpeter/himate/db/LessonPendingStore.java`（新增 `listAdoptedTitles(int limit)`）
- 测试：`backend/src/test/java/top/dddpeter/himate/project/ProjectDocsReaderTest.java`

**设计决定（锁定，不留选择余地）：**
- 注入位置：`sectionFor(Path dir)` 组装段落的**最前**（教训优先级高于 README 通用说明）。
- 教训来源：`{projectRoot}/docs/lessons/*.md` 按文件名倒序取最近 **5** 条，每条截 1500 字符（同 clampForTest 保头保尾），段落整体上限 **8000** 字符（`MAX_LESSONS_CHARS` 常量）。
- 段落头：`## 已确认教训（近 5 条，遵守避免重蹈）`——确切文案。
- 单条读取/解析失败：`log.debug` 跳过该条继续下一条（对齐审查重点 5）。
- 目录不存在/无文件：返回空串，不产生空 section。

- [ ] **步骤 1：编写失败的测试**

```java
@Test
void 教训段落注入最近五条且单条损坏不影响其余() throws Exception {
    Path dir = tempDir;
    Files.createDirectories(dir.resolve("docs/lessons"));
    Files.writeString(dir.resolve("docs/lessons/2026-12-a.md"), "教训A正文");
    Files.writeString(dir.resolve("docs/lessons/2026-12-b.md"), "教训B正文");
    Files.writeString(dir.resolve("docs/lessons/2026-12-c.md"), "");  // 空文件跳过
    String section = new ProjectDocsReader(null).sectionFor(dir);     // lessons 段不依赖 ProjectStore
    assertTrue(section.startsWith("## 已确认教训（近 5 条，遵守避免重蹈）"));
    assertTrue(section.contains("教训A正文") && section.contains("教训B正文"));
    assertFalse(section.contains("## 项目约定"));  // 无 AGENTS.md 时不出现空约定段
}
```

（`tempDir` 用 `@TempDir`；`new ProjectDocsReader(null)` 可行前提：lessons 读取路径不触碰 `projects` 字段——实现时把 lessons 段落组装放在 `projects` 判空之前。）

- [ ] **步骤 2：运行测试验证失败**

同任务 1 命令模式，`-Dtest='ProjectDocsReaderTest'`。预期 FAIL：现返回不含教训段。

- [ ] **步骤 3：实现 lessons 段落组装**

私有方法 `String lessonsSection(Path dir)`：glob `docs/lessons/*.md` → 文件名倒序 → 前 5 → 逐条 clampForTest(1500) → 拼接限幅 8000。在 `sectionFor(Path)` 的 blocks 列表头部插入。

- [ ] **步骤 4：运行测试验证通过** 同上，预期 PASS。

- [ ] **步骤 5：Commit**

```bash
git add backend/src/main/java/top/dddpeter/himate/project/ProjectDocsReader.java backend/src/test/java/top/dddpeter/himate/project/ProjectDocsReaderTest.java
git commit -m "feat(project): 已采纳教训正文注入 system——近 5 条限幅，不再依赖 AGENTS 指针行间接可达"
```

---

### 任务 3：MCP 工具 schema 占比遥测（先测量，不裁剪）

**文件：**
- 修改：`backend/src/main/java/top/dddpeter/himate/config/McpFirstToolProvider.java`（provideTools 内遥测）
- 测试：`backend/src/test/java/top/dddpeter/himate/config/McpFirstToolProviderTelemetryTest.java`（新建）

**设计决定：**
- 遥测口径：每个 ToolProviderResult 的 `tools()` 序列化后字符数（`ToolSpecifications` → JSON，langchain4j 自带 `Json.fromJson` 同源序列化器，或直接 `tool.toString()`——实现时以能在日志稳定复现为准，二选一后写死）。
- 输出粒度：单行 INFO 汇总 `toolSchemaChars: builtin=N, mcp:{serverCode=M, ...}, total=T`；`log.debug` 另打 per-tool top10 明细。
- 频率控制：每 sessionId 每 60s 最多一条 INFO（ConcurrentHashMap 记 lastLogAt），防止流式高频刷屏。
- **本任务不裁剪任何工具**——裁剪策略等遥测数据跑 2-3 天后单独拍板（写入 plan 附录 B 待办）。

- [ ] **步骤 1：编写失败的测试**

```java
@Test
void 遥测汇总单行含各来源字符量() {
    // mock McpManager 返回固定 ToolProviderResult（2 工具），断言 logback 捕获的 INFO 行
    // 含 "builtin=" 与 "mcp:" 与 "total="，且 60s 内第二次调用不产生第二条 INFO
}
```

（logback 捕获用 `ListAppender` 挂 root logger，测试内 `@BeforeEach` 附加 `@AfterEach` 摘除。）

- [ ] **步骤 2：运行验证失败** → **步骤 3：实现**（遥测方法 + 限频 map，`provideTools` 末尾调用）→ **步骤 4：验证通过** → **步骤 5：Commit**

```bash
git commit -m "feat(mcp): 工具 schema 字符量遥测——量化出站 prompt 的 MCP 占比，裁剪决策等数据"
```

---

### 任务 4：devtest 回归 + 台上验证

- [ ] `bash backend/devtest.sh` 全绿（project/config 包改动推导范围）
- [ ] 构建上台后实测：给挂接 himate 项目的会话发消息，`grep "已确认教训" ~/.himate/logs/himate.log` 对应出站侧日志取证教训段进入（或以 ProjectDocsReader 的 debug 日志取证段落组装）
- [ ] 观察 3 天 `toolSchemaChars` 遥测，回填附录 B 决定是否做裁剪任务

---

## 附录 A：方案评估结论（证据修正记录）

| 原方案判断 | 取证结果 | 修正 |
|---|---|---|
| 阶段 4 教训注入未做 | LessonAdoptService 已写 docs/lessons+AGENTS.md 指针；ProjectDocsReader 注入 AGENTS.md | **链路已闭环**，但 AGENTS.md 9291 字符 > 上限 8000 且 clamp 纯头部截断——指针行恰好被截掉，注入实际失效 |
| 出站瘦身：47K schema 是大头 | llm_call_stats 实测近 3 天 avg 102K / max 456K；内置 20 工具注解仅 864 字符 | 大头待定位（疑 MCP server 全量 schema），先遥测后裁剪 |
| SQLite 加 WAL 是机会 | DbConfig L66 已 `PRAGMA journal_mode=WAL` | 划掉，无此任务 |
| HiMateService 3377 行拆分 | 属实 | 本轮不做——无用户可见收益，纯重构放最后 |
| 双模型分工 | IntentClassifier+profile-id+effort 链路已通 | 缺复杂度分级路由，改动面大收益不确定，**本轮不做**，遥测数据足够后再议 |

## 附录 B：待数据拍板的后续（不在本计划内）

- [ ] 任务 3 遥测跑 2-3 天后：MCP 工具裁剪策略（预算制/白名单/按会话场景过滤，三选一）
- [ ] lessons_pending 有候选蒸馏出来后：观察注入段落对编码质量的实际影响
- [ ] 双模型分工（复杂任务升级强模型出计划、flash 执行）
