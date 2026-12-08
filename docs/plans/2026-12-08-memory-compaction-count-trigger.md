# 会话记忆压缩条数触发 + 占用显示防御 实现计划

> **面向 AI 代理的工作者：** 必需子技能：使用 subagent-driven-development（推荐）或 executing-plans 逐任务实现此计划。步骤使用复选框（`- [ ]`）语法来跟踪进度。

**目标：** 让摘要压缩在大上下文窗口模型上真正触发（条数维度），并让上下文占用指示在服务端缺数据时诚实显示「未知」。

**架构：** `AutoCompactingChatMemory.compactIfNeeded()` 的触发条件从「token ≥ 窗口×0.6」扩为「token 或条数任一越线」（条数线 0.8×硬上限 200=160 条）——治「1M 窗口下摘要压缩数学上永不可达、硬裁成唯一裁剪路径」的结构性缺陷。配套：记忆阈值解析按会话当前模型档案取（修 profileSupplier 恒用 defaultProfile 的隐患），前端占用环在 contextTokens 缺失时显示 `--` 而非回退累计输入。

**技术栈：** Java 21 / Spring Boot 3.4（后端）、React + TypeScript + Vite（前端）、JUnit 5 + Mockito、SQLite（MemoryCheckpointStore）。

**规格：** 无独立规格文档，本计划自包含。诊断依据（2026-12-08 事故复盘）：会话 1796609282040-a9y3wd 在 1M 窗口模型上 66 条 HARD_TRIM、0 条 COMPACT——token 触发线 = 1,048,576×0.6 ≈ 62.9 万 tok，而 200 条消息上限最多装 4~5 万 tok，摘要压缩不可达；同一事故中开发后端 usage 事件缺 contextTokens，前端 `ContextRing.tsx:45` 回退到累计 inputTokens（≈102 万）显示 "1.0M/1.0M" 红环。

## 实证调研附录（2026-12-08 复核）

> **复核结论：本计划引用的全部代码事实已逐条核对，全部属实**——`compactIfNeeded()` 守卫确在 `AutoCompactingChatMemory.java:627-632`（token-only）；`add()` 末尾 `:332` 调 `compactIfNeeded()`（硬裁后同轮接应的前提成立）；`memoryFor` 的 profileSupplier 恒用 `defaultProfile()`（`AssistantRegistry.java:815-817`，隐患属实）；`compactSessionMemory` `:300`、`chatMemoryProvider` `:386`/`:420`（buildSync/buildStream 作用域均有 profileId）、`cleanupExpiredMemory` `:837`（`memoryStore.remove` 在 `:845`）、`DEFAULT_PROFILE_ID` `:55`、`profileCatalog` `:102` 均核对无误；既有测试 `smallWindowNeverCompacts`（`:201`，4 条消息被 `size() <= KEEP_RECENT/2=4` 地板守卫保护，「或」条件不影响）、`hardTrimDropsOldestBeyond200`（`:225`，硬裁走 add() 自身 size>200 路径，与压缩成败无关）、`hardTrimAlsoArchivesDroppedMessages`（`:302`）、fixture 4 参签名/`Db.jdbc()`/`"test-session"` memoryId、`MemoryCheckpointStore.KIND_HARD_TRIM="HARD_TRIM"`、`ModelProfile` 为 Lombok `@Data`（setId/setStreaming 存在）、`ModelProfileCatalog.findById` `:84`、AssistantRegistryTest 已 import Mockito、`ContextRing.tsx:45` 回退链、`types/index.ts:83` `contextTokens?: number`、useSSE.ts usage 白名单、`--color-muted/success/warning/error`（index.css:19/52/53/54）、bfeccde（compactNow 语义）、「生成中 busy 拒绝」（HiMateService.java:1868-1888）——全部成立。以下为同日调查的实测数据，作为诊断依据的量化补充。

**占用显示偏低 ~2×（口径问题；任务 4 只修缺失分支，不改数值口径）：**
- 活跃会话 1796609282040-a9y3wd（档案 8897ed45 qwen-cw-tp3/deepseek，context_window=1048576）：圆环显示 contextTokens=**40,376（3.85%）**，真实单次请求 input=**76,057（7.25%）**（LLM 调用日志 12:43:50，消息=196）——估算漏掉 **~35.7k 常量注入**（工具 schema + 160 技能目录 + 系统组装）。
- 窗口文本本身估算准确：估算 40.4k ≈ 真实窗口 40k（CJK 1 tok/字与 ASCII 4 字符/tok 在此会话恰好抵消）。偏差全部来自注入不计入，估算器本身无需修。
- 窗口 token 分布（197 条 = 1 system + 43 user + 83 AI + 70 tool）：AI 消息（含工具调用参数 JSON）**22.7k** > 工具结果 **15.7k** > 用户消息 **1.4k** > system **0.7k**——agentic 工具循环是记忆膨胀主体；此会话 172 条 ≈ 21k tok，条数线 160 与体量当量差距 ~10×，条数维度先到与 token 维度在大窗口模型上是两个量级。
- 「估算 + 注入 offset（启动实测一次）」可让圆环变真实口径（显示 ~7.25%），为可选后续项，不在本计划范围。

**压缩触发面（任务 1 的实证基础）：**
- memory_checkpoints 全库 101 条：**HARD_TRIM=101（66+29+6 三会话），COMPACT=0**——token 线在全库从未触发过，硬裁是唯一裁剪路径，与计划诊断一致。
- 1M 档案阈值 = 62.9 万 tok；200 条上限实测装 4.0 万 tok（40,376/197 条）——token 线数学不可达，实测确认计划数字。
- 66 次 HARD_TRIM 集中于单会话单日：agentic 回合一轮加十余条消息，反复过 200 线反复小裁——「掉出窗外」而非「摘要保留」，检查点表随之膨胀。
- 小窗口模型风险量化：128k 档案估算阈值 76.8k + 35.7k 注入 ≈ 112.5k < 128k（0.6 余量恰好覆盖注入，踩线可用）；32k 档案注入本身就超窗。任务 3 的按会话档案解析是前置修复——128k 会话不再被 1M 默认档案的阈值骗过。

**显示链路事实（任务 4 基础）：**
- usage 事件只在 `onCompleteResponse` 发（HiMateService.java:1282）——流式期间与硬裁/压缩后圆环滞后到下一轮才刷新；`usagePayload` 仅在 contextTokens>0 时放键（记忆未建/多实例/旧后端时缺失）→ `ContextRing.tsx:45` 回退累计 inputTokens，红环事故机制成立。
- 圆环颜色阈值与后端常量同口径对齐：黄 0.6 = `COMPACT_CONTEXT_RATIO`、红 0.85 = `DEGRADE_CEILING_RATIO`。

**设计取舍确认（调查建议 vs 本计划）：** 调查曾提「HARD_MAX_MESSAGES 按窗口分档放宽」，本计划改用「条数线 160 触发摘要」——**更优**：200 条失控兜底不动（安全面零变化），摘要压缩在硬裁前把窗口收拢成「摘要 + 近期原文」循环，1M 模型的记忆形式从滑窗丢弃升级为摘要保留。分档放宽可作后续独立提案，与条数线不冲突。

## 全局约束

- Checkstyle 在 `mvn compile` validate 阶段强制执行（backend/checkstyle.xml），违规即构建失败
- 本机 Linux：单测直接 `mvn test`（AGENTS.md 的 `-Djava.io.tmpdir` 参数是 Windows 专属，Linux 不需要）
- push 前：`cd backend && mvn -q compile` 且 `mvn -q test` 全量通过；前端改动 `cd frontend && npm run build` 通过
- 注释、日志、commit message 全中文；conventional commits（feat/fix/test + scope）
- 不改 `compactNow()` 手动压缩语义（bfeccde 刚落地：绕过阈值/冷却/防抖，保留 compacting 互斥）；不改「会话生成中不能压缩→busy 拒绝」约束
- 复用 `AutoCompactingChatMemoryTest` 现有装配（`fixture()` / `InMemoryStore` / `FakeSummaryModel` / `phases()`），不另起炉灶

## 审查重点（Review Focus）

1. **摘要持续失败时**：退避期 `noCompactBeforeAt` 挡住每次 add 的重试，此时硬裁+归档兜底、窗口绝不膨胀——既有 `hardTrimDropsOldestBeyond200`（摘要返回 null）钉住。
2. **条数触发被防抖挡住时**（摘要区增量 <500 tok / SUCCESS_COOLDOWN 内）：窗口可停在 160~200 条区间，属预期（防抖优先），但 `HARD_MAX_MESSAGES` 硬裁必须仍兜底——任务 2 的测试钉住。
3. **超小窗口档案**（如 contextWindow=1000）：token 线（600）与条数线（160）同时存在取「或」，不得回归 `smallWindowNeverCompacts`。
4. **前端 contextTokens 缺失**（多实例/记忆未建/旧后端）：显示 `--` + 中性色 + 悬停解释，绝不拿 inputTokens 冒充占用率。
5. **profileIdBySession 内存泄漏**：`cleanupExpiredMemory` 清 memoryStore 时必须同步清理；`profileId == null` 时不得覆盖已有记录。

## 文件结构

- 修改：`backend/src/main/java/top/dddpeter/himate/memory/AutoCompactingChatMemory.java`（新增条数线常量；`compactIfNeeded()` 触发条件取「或」）
- 修改：`backend/src/test/java/top/dddpeter/himate/memory/AutoCompactingChatMemoryTest.java`（+2 用例：纯条数触发；硬裁后同轮接应压缩）
- 修改：`backend/src/main/java/top/dddpeter/himate/service/AssistantRegistry.java`（会话→最近档案 id 追踪；静态解析器；cleanup 同步清理）
- 修改：`backend/src/test/java/top/dddpeter/himate/service/AssistantRegistryTest.java`（+解析器用例）
- 修改：`frontend/src/components/Chat/ContextRing.tsx`（contextTokens 缺失防御）

设计取舍：原建议「硬裁前从未 COMPACT 过则先压一次」不再单独立任务——条数线 160 < 硬裁线 201，压缩天然先于硬裁获得机会；硬裁后剩余窗口（≈192 条）必然满足条数线，同一条 `add()` 末尾的 `compactIfNeeded()` 即接应压缩（任务 2 回归钉验证此接应）。摘要持续失败时退避挡重试、硬裁归档兜底，是正确的降级次序，不强行「裁前压」。

---

### 任务 1：压缩触发加消息数维度

**文件：**
- 修改：`backend/src/main/java/top/dddpeter/himate/memory/AutoCompactingChatMemory.java:83-86`（常量区，`COMPACT_CONTEXT_RATIO` 之后）
- 修改：`backend/src/main/java/top/dddpeter/himate/memory/AutoCompactingChatMemory.java:627-632`（`compactIfNeeded()` 触发条件）
- 测试：`backend/src/test/java/top/dddpeter/himate/memory/AutoCompactingChatMemoryTest.java`

- [ ] **步骤 1：编写失败的测试**

在 `AutoCompactingChatMemoryTest` 追加（放在 `hardTrimAlsoArchivesDroppedMessages` 之后）：

```java
@Test
void countTriggerCompactsEvenWhenTokenThresholdUnreachable() {
    // 172 条短消息：token 远够不着 1e9 阈值（复刻 1M 窗口下 token 线不可达），
    // 但条数越过 160 条线——修复前不压缩，修复后必须压
    List<ChatMessage> seed = new ArrayList<>();
    seed.add(SystemMessage.from("sys"));
    String body = "内容".repeat(60); // 每条约 38 tok，摘要区 ≈160 条 ≈6k tok ≥ 500 起摘线
    for (int i = 0; i < 170; i++) {
        seed.add(UserMessage.from("问题" + i + body));
    }
    Fixture f = fixture("条数触发摘要。", seed, newStore(newDb(true)), Double.POSITIVE_INFINITY);

    f.memory().add(UserMessage.from("新问题"));

    assertTrue(phases(f).contains("compacted"), "条数越线必须触发摘要压缩: " + phases(f));
    List<ChatMessage> msgs = f.memory().messages();
    assertInstanceOf(AiMessage.class, msgs.get(1), "摘要 AiMessage 紧随 system");
    assertTrue(((AiMessage) msgs.get(1)).text().contains("条数触发摘要。"));
}
```

- [ ] **步骤 2：运行测试验证失败**

运行：`cd /works/workspace/ai/himate/backend && mvn -q test -Dtest=AutoCompactingChatMemoryTest`
预期：FAIL，报错 "条数越线必须触发摘要压缩: []"（phases 为空，token 估算 ≈6.5k 远小于 POSITIVE_INFINITY，修复前不压缩）

- [ ] **步骤 3：实现条数触发**

在 `COMPACT_CONTEXT_RATIO`（`:86`）之后新增常量：

```java
/**
 * 压缩触发的条数线（0.8×硬上限）：token 线（窗口×比例）在超大窗口模型上数学上不可达——
 * 1M 窗口的 0.6 线是 62.9 万 tok，而 {@link #HARD_MAX_MESSAGES} 上限的窗口最多装 4~5 万 tok，
 * 摘要压缩永远轮不到，条数硬裁成了唯一裁剪路径（2026-12-08 会话 1796609282040-a9y3wd 实证：
 * 66 条 HARD_TRIM、0 条 COMPACT）。条数到线也必须触发摘要压缩。
 */
static final int COMPACT_TRIGGER_MESSAGES = (int) Math.round(HARD_MAX_MESSAGES * 0.8);
```

把 `compactIfNeeded()` 开头（`:628-632`）的守卫：

```java
List<ChatMessage> current = messages.get();
double threshold = effectiveThresholdTokens();
if (estimateTokens(current) < threshold || current.size() <= KEEP_RECENT / 2) {
    return;
}
```

改为（触发条件取「或」，其余逻辑不动）：

```java
List<ChatMessage> current = messages.get();
double threshold = effectiveThresholdTokens();
// 触发条件取「或」：token 越线（常规窗口的路径）或条数越线（超大窗口模型的现实路径）
boolean overTokens = estimateTokens(current) >= threshold;
boolean overCount = current.size() >= COMPACT_TRIGGER_MESSAGES;
if ((!overTokens && !overCount) || current.size() <= KEEP_RECENT / 2) {
    return;
}
```

- [ ] **步骤 4：运行测试验证通过**

运行：`cd /works/workspace/ai/himate/backend && mvn -q test -Dtest=AutoCompactingChatMemoryTest`
预期：PASS（既有用例全绿——含 `smallWindowNeverCompacts`、`hardTrimDropsOldestBeyond200`，它们分别用极小阈值和摘要失败路径，不受「或」条件影响）

- [ ] **步骤 5：Commit**

```bash
git add backend/src/main/java/top/dddpeter/himate/memory/AutoCompactingChatMemory.java backend/src/test/java/top/dddpeter/himate/memory/AutoCompactingChatMemoryTest.java
git commit -m "feat(memory): 压缩触发加消息数维度，大窗口模型摘要压缩不再永不可达"
```

### 任务 2：硬裁后同轮接应压缩（回归钉，test-only）

**文件：**
- 测试：`backend/src/test/java/top/dddpeter/himate/memory/AutoCompactingChatMemoryTest.java`

- [ ] **步骤 1：追加接应压缩的回归测试**

```java
@Test
void countTriggerFiresRightAfterHardTrimInSameAdd() {
    // 210 条种子 + add 一条即越硬上限：硬裁先裁窗（HARD_TRIM 归档），紧随其后的
    // compactIfNeeded 必须按条数线接应摘要压缩——旧内容不再「只裁不摘」静默消失
    Db db = newDb(true);
    List<ChatMessage> seed = new ArrayList<>();
    seed.add(SystemMessage.from("sys"));
    for (int i = 0; i < 210; i++) {
        seed.add(UserMessage.from("m" + i + "内容".repeat(40)));
    }
    Fixture f = fixture("硬裁接应摘要。", seed, newStore(db), Double.POSITIVE_INFINITY);

    f.memory().add(UserMessage.from("latest"));

    assertTrue(phases(f).contains("compacted"), "硬裁后必须接应压缩: " + phases(f));
    assertTrue(f.memory().messages().size() <= 2 + AutoCompactingChatMemory.KEEP_RECENT + 2,
            "压缩后窗口收拢: " + f.memory().messages().size());
    Integer trims = db.jdbc().queryForObject(
            "SELECT COUNT(*) FROM memory_checkpoints WHERE session_id = ? AND kind = ?",
            Integer.class, "test-session", MemoryCheckpointStore.KIND_HARD_TRIM);
    assertTrue(trims != null && trims > 0, "硬裁原文必须已归档");
}
```

- [ ] **步骤 2：运行测试验证通过**

运行：`cd /works/workspace/ai/himate/backend && mvn -q test -Dtest=AutoCompactingChatMemoryTest`
预期：PASS。这是任务 1 行为的回归钉（预期直接绿）；若 FAIL，说明任务 1 的触发条件有漏洞（如硬裁后窗口不满足条数线），回任务 1 修实现而不是放宽断言。

- [ ] **步骤 3：Commit**

```bash
git add backend/src/test/java/top/dddpeter/himate/memory/AutoCompactingChatMemoryTest.java
git commit -m "test(memory): 硬裁后同轮按条数线接应摘要压缩的回归钉"
```

### 任务 3：会话记忆阈值按会话当前模型档案解析

**文件：**
- 修改：`backend/src/main/java/top/dddpeter/himate/service/AssistantRegistry.java:128` 附近（新增字段）、`:300`（compactSessionMemory）、`:386`/`:420`（chatMemoryProvider 捕获 profileId）、`:811-834`（memoryFor 签名与供给器）、`:837-849`（cleanupExpiredMemory 同步清理）
- 测试：`backend/src/test/java/top/dddpeter/himate/service/AssistantRegistryTest.java`

背景：`memoryFor` 的 profileSupplier 恒用 `defaultProfile()`（`:817`），会话切换模型后压缩阈值仍按默认档案的窗口算（如默认 1M、会话模型 128k → 阈值按 62.9 万算，压缩永不触发）。修法：chatMemoryProvider 构建时捕获所属 assistant 的 profileId，按会话记录「最近使用的档案 id」，记忆解析阈值时按它查目录，查不到回退默认档案。

- [ ] **步骤 1：编写失败的测试（静态解析器）**

`AssistantRegistryTest` 追加（Mockito 已在用，`ModelProfileCatalog` 可直接 mock）：

```java
@Test
void sessionProfileResolutionFallsBackToDefault() {
    var catalog = mock(top.dddpeter.himate.service.ModelProfileCatalog.class);
    var p1 = new top.dddpeter.himate.model.ModelProfile();
    p1.setId("p1");
    Mockito.lenient().when(catalog.findById("p1")).thenReturn(p1);
    var fallback = new top.dddpeter.himate.model.ModelProfile();
    fallback.setId("default");

    assertSame(fallback, AssistantRegistry.resolveSessionProfile(null, catalog, fallback), "null 回默认");
    assertSame(fallback, AssistantRegistry.resolveSessionProfile("default", catalog, fallback), "\"default\" 回默认");
    assertSame(fallback, AssistantRegistry.resolveSessionProfile("gone", catalog, fallback), "未知 id 回默认");
    assertSame(fallback, AssistantRegistry.resolveSessionProfile("p1", null, fallback), "目录缺失回默认");
    assertSame(p1, AssistantRegistry.resolveSessionProfile("p1", catalog, fallback), "会话档案命中");
}
```

- [ ] **步骤 2：运行测试验证失败**

运行：`cd /works/workspace/ai/himate/backend && mvn -q test -Dtest=AssistantRegistryTest`
预期：编译失败，报 `resolveSessionProfile` 符号不存在。

- [ ] **步骤 3：实现追踪与解析**

`AssistantRegistry` 改动（4 处）：

1. `memoryStore` 字段（`:128`）之后新增：

```java
/** 会话最近一次所用模型档案 id（chatMemoryProvider 捕获；压缩阈值按它解析窗口，null=未见过/默认）。 */
private final ConcurrentHashMap<String, String> profileIdBySession = new ConcurrentHashMap<>();
```

2. 新增静态解析器（放在 `defaultProfile()`（`:356-358`）旁边；包级可见供单测）：

```java
/**
 * 解析会话生效档案：档案 id 为空/"default"、目录缺失或档案已被删时回退 fallback（默认档案）。
 * 供会话记忆按当前模型窗口算压缩阈值——恒用默认档案会在切换模型后算错阈值（1M 默认 + 128k 会话
 * 模型 → 阈值 62.9 万 tok 永不可达）。
 */
static ModelProfile resolveSessionProfile(String profileId, ModelProfileCatalog catalog, ModelProfile fallback) {
    if (catalog == null || profileId == null || DEFAULT_PROFILE_ID.equals(profileId)) {
        return fallback;
    }
    ModelProfile p = catalog.findById(profileId);
    return p != null ? p : fallback;
}
```

3. `memoryFor` 改签名并记录追踪（`:811-817`），供给器改用解析器：

```java
private AutoCompactingChatMemory memoryFor(String id, String profileId) {
    memoryLastAccess.put(id, System.currentTimeMillis());
    if (profileId != null) {
        profileIdBySession.put(id, profileId);
    }
    return memoryStore.computeIfAbsent(id, k -> {
        AutoCompactingChatMemory memory = new AutoCompactingChatMemory(
                k,
                ref -> new AutoCompactingChatMemory.ModelProfileRef(
                        resolveSessionProfile(profileIdBySession.get(k), profileCatalog, defaultProfile()),
                        modelFactory::chatModelOf, modelFactory::streamingChatModelOf),
```

（构造参数其余部分、`bindStore`/`setCurrentTaskSupplier`/`setRecentReadProbe` 尾段不动。）

4. 调用点接线：`:386` 与 `:420` 的 `.chatMemoryProvider(id -> memoryFor(id.toString()))` 均改为 `.chatMemoryProvider(id -> memoryFor(id.toString(), profileId))`（`buildSync`/`buildStream` 作用域里已有 `profileId` 参数）；`:300` 的 `compactSessionMemory` 改为 `return memoryFor(sessionId, profileIdBySession.get(sessionId)).compactNow();`。

5. `cleanupExpiredMemory`（`:837-849`）在 `memoryStore.remove(id)` 旁补一行 `profileIdBySession.remove(id);`，两表同生命周期，防泄漏。

- [ ] **步骤 4：运行测试验证通过**

运行：`cd /works/workspace/ai/himate/backend && mvn -q test -Dtest=AssistantRegistryTest`
预期：PASS（既有用例全绿——chatMemoryProvider 行为不变，只是多传一个捕获参数）。

- [ ] **步骤 5：Commit**

```bash
git add backend/src/main/java/top/dddpeter/himate/service/AssistantRegistry.java backend/src/test/java/top/dddpeter/himate/service/AssistantRegistryTest.java
git commit -m "fix(assistant): 会话记忆压缩阈值按会话当前模型档案解析"
```

### 任务 4：ContextRing 在 contextTokens 缺失时显示未知

**文件：**
- 修改：`frontend/src/components/Chat/ContextRing.tsx:43-53`（计算区）、`:66-71`（label）、`:72`（aria-label）、`:81-95`（hover tip）

背景：`ContextRing.tsx:45` `used = usage?.contextTokens ?? usage?.inputTokens ?? 0` 在 contextTokens 缺失时回退累计 inputTokens，除以窗口后显示 100% 红环（事故实拍 "1.0M/1.0M"）。类型 `UsageInfo.contextTokens?: number` 已是可选，缺失即信号，不加后端标记（useSSE.ts:280 是显式白名单映射，加键要动三处，YAGNI）。

- [ ] **步骤 1：实现防御逻辑**

计算区（`:41-53`）改为：

```ts
const estimated = !usage?.contextWindow
const windowTokens = usage?.contextWindow && usage.contextWindow > 0 ? usage.contextWindow : ESTIMATED_WINDOW
// 上下文占用按服务端记忆窗口的体量算：inputTokens 是一轮内多次模型调用（工具循环）的累计值，
// 带 agentic 轮次时能到真实上下文的十几倍，不能当占用率用。contextTokens 缺失（旧后端/记忆
// 未建/多实例）时显示「--」——绝不拿累计输入冒充占用率（2026-12-08 "1.0M/1.0M 红环" 事故实证）
const contextKnown = usage?.contextTokens != null && usage.contextTokens > 0
const used = contextKnown && usage ? usage.contextTokens : 0
const ratio = contextKnown ? Math.min(used / windowTokens, 1) : 0
const pct = Math.round(ratio * 100)
const unknownUsage = usage != null && !contextKnown
// 占用未知给中性灰；越高颜色越暖：绿 → 黄 → 红
const color = unknownUsage
  ? 'var(--color-muted)'
  : ratio > 0.85 ? 'var(--color-error)' : ratio > 0.6 ? 'var(--color-warning)' : 'var(--color-success)'
```

label（`:67-71`）改为：

```tsx
{usage && (
  <span className="ctx-ring__label" style={{ color }}>
    {unknownUsage ? '--' : fmtTokens(used)} / {fmtTokens(windowTokens)}
  </span>
)}
```

aria-label（`:72`）里 `usage ? \`上下文 ${pct}% · ...\` : '上下文占用'` 改为 `unknownUsage ? '上下文占用未知' : usage ? \`上下文 ${pct}% · ${fmtTokens(used)}/${fmtTokens(windowTokens)} tokens\` : '上下文占用'`。

hover tip（`:81-95`）内、`cachedPct` 行之后追加：

```tsx
{unknownUsage && (
  <>
    <br />
    <i>服务端未上报窗口占用，本轮累计输入 {usage.inputTokens != null ? fmtTokens(usage.inputTokens) : '--'}（含工具循环的各次调用，不代表占用）</i>
  </>
)}
```

（`:86-91` 既有「本轮累计输入」行带 `contextTokens != null` 条件，不会与新增行重复。`cachedPct` 仍按 inputTokens 口径算，不动。）

- [ ] **步骤 2：构建验证**

运行：`cd /works/workspace/ai/himate/frontend && npm run build`
预期：`tsc -b` 无类型错误、`vite build` 成功。

- [ ] **步骤 3：Commit**

```bash
git add frontend/src/components/Chat/ContextRing.tsx
git commit -m "fix(chat): contextTokens 缺失时上下文指示显示未知而非回退累计输入"
```

### 任务 5：收尾门禁

- [ ] **步骤 1：全量后端测试**

运行：`cd /works/workspace/ai/himate/backend && mvn -q test`
预期：BUILD SUCCESS，0 Failures（此前基线 760 用例 + 新增 3 个）。

- [ ] **步骤 2：复查工作树**

运行：`git status --short`
预期：只剩本计划的提交（本仓库常有多个 AI 会话并行开发，剩余新改动属于别人进行中的工作，不要代提、不要回滚）。

- [ ] **步骤 3：push**

运行：`git push`（推前确认任务 5 步骤 1、2 均绿）。
