package top.dddpeter.himate.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.db.DbConfig;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AutoCompactingChatMemory 核心行为测试：压缩触发、同步写回、检查点归档、分块摘要、
 * 工具序列边界、失败退避。摘要模型用 fake ChatModel；检查点用临时 SQLite。
 */
class AutoCompactingChatMemoryTest {

    @TempDir
    Path tempDir;

    /** 记录收到的 prompt 的 fake 摘要模型；reply 为 null 模拟空摘要。 */
    static class FakeSummaryModel implements ChatModel {
        // 并行分块摘要下多线程并发调用 chat，必须线程安全集合（普通 ArrayList 并发 add 会失索引）
        final List<String> prompts = java.util.Collections.synchronizedList(new ArrayList<>());
        private final String reply;
        FakeSummaryModel(String reply) { this.reply = reply; }
        @Override public String chat(String prompt) { prompts.add(prompt); return reply; }
    }

    /** 被测对象四件套：记忆 + fake 同步模型 + fake 流式模型 + 收到的进度事件。 */
    private record Fixture(AutoCompactingChatMemory memory, FakeSummaryModel model,
                           FakeStreamingModel streaming,
                           List<AutoCompactingChatMemory.CompactionEvent> events) {}

    private record Db(SimpleDriverDataSource ds, JdbcTemplate jdbc) {}

    private Db newDb(boolean withSchema) {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        if (withSchema) {
            DbConfig.initSchema(jdbc);
        }
        return new Db(ds, jdbc);
    }

    private static MemoryCheckpointStore newStore(Db db) {
        return new MemoryCheckpointStore(db.jdbc(), new DataSourceTransactionManager(db.ds()),
                new ObjectMapper());
    }

    private static Fixture fixture(String summary, List<ChatMessage> seed, MemoryCheckpointStore store,
                                   double threshold) {
        top.dddpeter.himate.model.ModelProfile profile = new top.dddpeter.himate.model.ModelProfile();
        profile.setStreaming(false); // 存量用例断言同步路径 prompt；流式优先行为见专用用例
        return fixture(profile, summary, seed, store, threshold);
    }

    /** 带自定义档案的装配：同步/流式 fake 摘要模型各一份，分别记录收到的 prompt。 */
    private static Fixture fixture(top.dddpeter.himate.model.ModelProfile profile, String summary,
                                   List<ChatMessage> seed, MemoryCheckpointStore store, double threshold) {
        FakeSummaryModel model = new FakeSummaryModel(summary);
        FakeStreamingModel streaming = new FakeStreamingModel(summary);
        UnaryOperator<AutoCompactingChatMemory.ModelProfileRef> supplier =
                ref -> new AutoCompactingChatMemory.ModelProfileRef(profile, p -> model, p -> streaming);
        List<AutoCompactingChatMemory.CompactionEvent> events = new ArrayList<>();
        AutoCompactingChatMemory m = new AutoCompactingChatMemory("test-session", supplier, threshold, store, events::add);
        m.bindStore(new InMemoryStore(seed));
        return new Fixture(m, model, streaming, events);
    }

    /** 流式摘要 fake：记录 chat(String, handler) 最终路由到的请求文本；reply 为 null/"" 模拟空摘要。 */
    static class FakeStreamingModel implements dev.langchain4j.model.chat.StreamingChatModel {
        // 并行分块摘要下多线程并发调用 chat，必须线程安全集合（普通 ArrayList 并发 add 会丢元素）
        final List<String> prompts = java.util.Collections.synchronizedList(new ArrayList<>());
        private final String reply;
        FakeStreamingModel(String reply) { this.reply = reply; }

        @Override public void chat(dev.langchain4j.model.chat.request.ChatRequest request,
                                   dev.langchain4j.model.chat.response.StreamingChatResponseHandler handler) {
            prompts.add(((dev.langchain4j.data.message.UserMessage) request.messages().get(0)).singleText());
            handler.onCompleteResponse(dev.langchain4j.model.chat.response.ChatResponse.builder()
                    .aiMessage(dev.langchain4j.data.message.AiMessage.from(reply == null ? "" : reply))
                    .build());
        }
    }

    /** 简易内存 store。 */
    static class InMemoryStore implements dev.langchain4j.store.memory.chat.ChatMemoryStore {
        private List<ChatMessage> data;
        InMemoryStore(List<ChatMessage> seed) { this.data = new ArrayList<>(seed); }
        @Override public List<ChatMessage> getMessages(Object memoryId) { return new ArrayList<>(data); }
        @Override public void updateMessages(Object memoryId, List<ChatMessage> messages) { this.data = new ArrayList<>(messages); }
        @Override public void deleteMessages(Object memoryId) { this.data = List.of(); }
    }

    private static List<ChatMessage> bigHistory(int rounds) {
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(SystemMessage.from("你是测试助手。"));
        // 每轮 ~4000 字符 ≈ 1000 token，两轮即超默认阈值（这里阈值传 1，任何消息都触发）
        String body = "内容".repeat(2000);
        for (int i = 0; i < rounds; i++) {
            msgs.add(UserMessage.from("问题" + i + body));
            msgs.add(AiMessage.from("回答" + i + body));
        }
        return msgs;
    }

    /** system 之后跟 count 对「工具调用 + 工具结果」，参数/结果各带独立标记。 */
    private static List<ChatMessage> toolRounds(int count, int argsChars, int resultChars) {
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(SystemMessage.from("sys"));
        for (int i = 0; i < count; i++) {
            ToolExecutionRequest req = ToolExecutionRequest.builder().id("t" + i).name("executeCommand")
                    .arguments("{\"command\":\"ARGS-" + i + "\"" + "a".repeat(argsChars) + "}").build();
            msgs.add(AiMessage.from(List.of(req)));
            msgs.add(ToolExecutionResultMessage.from("t" + i, "executeCommand",
                    "MARKER-" + i + " " + "x".repeat(resultChars)));
        }
        return msgs;
    }

    private static List<String> phases(Fixture f) {
        return f.events().stream().map(AutoCompactingChatMemory.CompactionEvent::phase).toList();
    }

    /** 手写构造记忆（不走 fixture 工厂）时的进度事件版。 */
    private static List<String> phases(List<AutoCompactingChatMemory.CompactionEvent> events) {
        return events.stream().map(AutoCompactingChatMemory.CompactionEvent::phase).toList();
    }

    @Test
    void compactsOldMessagesIntoSummaryAndKeepsRecent() {
        List<ChatMessage> seed = bigHistory(6); // system + 12 条
        Fixture f = fixture("这是摘要。", seed, newStore(newDb(true)), 1);

        f.memory().add(UserMessage.from("新问题"));

        List<ChatMessage> msgs = f.memory().messages();
        assertInstanceOf(SystemMessage.class, msgs.get(0), "system 保持在首位");
        assertInstanceOf(AiMessage.class, msgs.get(1), "折叠块 AiMessage 紧随 system");
        assertTrue(((AiMessage) msgs.get(1)).text().contains(AutoCompactingChatMemory.FOLD_BLOCK_HEAD));
        assertTrue(((AiMessage) msgs.get(1)).text().contains("这是摘要。"));
        // system + 折叠块 + 最近 KEEP_RECENT 条
        assertEquals(2 + AutoCompactingChatMemory.KEEP_RECENT, msgs.size());
        // 最近原文保留（最后一条是刚 add 的）
        assertInstanceOf(UserMessage.class, msgs.get(msgs.size() - 1));
        assertTrue(((UserMessage) msgs.get(msgs.size() - 1)).singleText().contains("新问题"));
    }

    @Test
    void markContextOverflowForcesFoldBelowEstimatorThreshold() {
        // provider 判超限而估算器未越线（中文按字估算偏乐观）时，强制信号必须让下一次 add 折一次；
        // 折成功后信号清除，不会每轮都强制折（对齐 pi 的 overflow 一次性恢复）
        List<ChatMessage> seed = bigHistory(5);   // ≈44k tok：低于 20 万阈值与 2 万增长门
        Fixture f = fixture("超限摘要。", seed, newStore(newDb(true)), 200_000);

        f.memory().add(UserMessage.from("普通问题"));
        assertEquals(0, AutoCompactingChatMemory.countFoldBlocks(f.memory().messages()), "未越线不该折叠");

        f.memory().markContextOverflow();
        f.memory().noCompactBeforeAt = 0;
        f.memory().add(UserMessage.from("超限后重试"));

        assertEquals(1, AutoCompactingChatMemory.countFoldBlocks(f.memory().messages()), "强制信号应触发一次折叠");
        assertTrue(f.events().stream().anyMatch(e -> "context-overflow".equals(e.reason())),
                "进度事件应带强制触发原因: " + f.events());
    }

    @Test
    void 连续折叠时第二次摘要只吃增量_旧块不重压() {
        // 核心算法性质（BC 增量折叠）：第二次折叠的输入 = [上一块尾, keepFrom) ——滑出保留区、
        // 尚未折过的原文；旧块文本不再进 prompt——这是「单次摘要输入恒小、根治大输入超时」的直接证据
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        String body1 = "一轮".repeat(8000);   // ~16000 tok/条
        for (int i = 0; i < 8; i++) {
            seed.add(UserMessage.from("U1-" + i + body1));
            seed.add(AiMessage.from("A1-" + i + body1));
        }
        Fixture f = fixture("第一块摘要。", seed, newStore(newDb(true)), 200_000);
        // 阈值 20 万：折后窗口（<14 万）不再过窗口门，第二次折叠由增长门在 add A2-新
        //（增量 2 条 3.2 万 ≥ 门 2 万）时单独触发，之后的增量 1 条 1.6 万 < 门不再连折

        f.memory().add(UserMessage.from("触发第一次"));           // 折叠 1：吃掉第一轮全部
        // 字符串版 fixture 默认关流式 → 摘要走同步 FakeSummaryModel，断言读 model() 而非 streaming()
        int promptsAfterFirst = f.model().prompts.size();
        assertTrue(promptsAfterFirst >= 1, "首次折叠应打摘要");
        f.memory().noCompactBeforeAt = 0;                          // 过冷却
        String body3 = "三轮".repeat(8000);
        f.memory().add(UserMessage.from("U2-新" + body3));
        f.memory().add(AiMessage.from("A2-新" + body3));
        f.memory().noCompactBeforeAt = 0;
        f.memory().add(UserMessage.from("触发第二次"));           // 折叠 2：只吃滑出保留区的原文

        int promptsAfterSecond = f.model().prompts.size();
        List<String> secondPrompts = f.model().prompts.subList(promptsAfterFirst, promptsAfterSecond);
        assertTrue(promptsAfterSecond > promptsAfterFirst, "第二次折叠应打摘要");
        // 增量 = 滑出保留区的旧原文（A1-4、U1-5）；U2-新/A2-新在保留区内不折叠
        assertTrue(secondPrompts.stream().anyMatch(p -> p.contains("U1-5")), "第二次摘要应吃滑出保留区的原文增量");
        for (String p : secondPrompts) {
            assertFalse(p.contains("第一块摘要。"), "旧折叠块文本不得进 prompt（不重压）");
            assertFalse(p.contains("U2-新"), "保留区新消息不参与折叠");
        }
        // 块序列累积：两条折叠块都活着，旧的未被替换
        List<ChatMessage> msgs = f.memory().messages();
        assertEquals(2, AutoCompactingChatMemory.countFoldBlocks(msgs), "两次折叠应累积两条块");
        assertTrue(((AiMessage) msgs.get(1)).text().contains("第一块摘要。"), "旧块原样保留");
        assertTrue(((AiMessage) msgs.get(2)).text().contains("折叠摘要 #2"), "新块追加在旧块之后");
    }

    @Test
    void toolSequenceIsNotSplitAcrossBoundary() {
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        String body = "内容".repeat(2000);
        // 构造：... AiMessage(tool) + ToolResult + 最近 8 条（最后 8 条开头恰好是 tool result）
        for (int i = 0; i < 3; i++) {
            seed.add(UserMessage.from("u" + i + body));
            seed.add(AiMessage.from("a" + i + body));
        }
        ToolExecutionRequest req = ToolExecutionRequest.builder().id("t1").name("search").arguments("{}").build();
        seed.add(AiMessage.from(List.of(req)));
        for (int i = 0; i < AutoCompactingChatMemory.KEEP_RECENT - 1; i++) {
            seed.add(UserMessage.from("r" + i + body));
        }
        seed.add(ToolExecutionResultMessage.from(req, "结果"));

        Fixture f = fixture("摘要", seed, newStore(newDb(true)), 1);
        f.memory().add(UserMessage.from("触发"));

        List<ChatMessage> msgs = f.memory().messages();
        // 写回边界遇到 tool result 会向前扩，摘要消息之后第一条不能是孤儿 ToolExecutionResultMessage
        for (int i = 2; i < msgs.size(); i++) {
            if (msgs.get(i) instanceof ToolExecutionResultMessage tr) {
                // 其请求必须出现在保留区内的 AiMessage 中
                boolean found = msgs.stream().anyMatch(x -> x instanceof AiMessage am
                        && am.toolExecutionRequests().stream().anyMatch(r -> r.id().equals(tr.id())));
                assertTrue(found, "tool result 孤儿：id=" + tr.id());
            }
        }
        assertTrue(msgs.size() > 3, "保留区应含 tool 序列整体");
    }

    @Test
    void failedSummaryKeepsWindowIntact() {
        List<ChatMessage> seed = bigHistory(6);
        Fixture f = fixture(null, seed, newStore(newDb(true)), 1); // 模型返回 null → 压缩失败

        f.memory().add(UserMessage.from("新问题"));

        assertEquals(seed.size() + 1, f.memory().messages().size(), "摘要失败时窗口不裁剪");
    }

    @Test
    void smallWindowNeverCompacts() {
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        seed.add(UserMessage.from("hi"));
        seed.add(AiMessage.from("hello"));
        Fixture f = fixture("摘要", seed, newStore(newDb(true)), 1);
        f.memory().add(UserMessage.from("again"));
        // 条数 ≤ KEEP_RECENT+2，即使 token 估算超阈值也不压缩
        assertEquals(4, f.memory().messages().size());
    }

    @Test
    void systemMessageIsReplacedNotAppended() {
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("旧 system"));
        seed.add(UserMessage.from("hi"));
        Fixture f = fixture("摘要", seed, newStore(newDb(true)), 1);
        f.memory().add(SystemMessage.from("新 system"));
        List<ChatMessage> msgs = f.memory().messages();
        assertEquals(2, msgs.size());
        assertEquals("新 system", ((SystemMessage) msgs.get(0)).text());
    }

    @Test
    void hardTrimDropsOldestBeyond200() {
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        for (int i = 0; i < AutoCompactingChatMemory.HARD_MAX_MESSAGES + 20; i++) {
            seed.add(UserMessage.from("m" + i));
        }
        Fixture f = fixture(null, seed, newStore(newDb(true)), 1); // 摘要失败走纯裁窗
        f.memory().add(UserMessage.from("latest"));

        assertTrue(f.memory().messages().size() <= AutoCompactingChatMemory.HARD_MAX_MESSAGES,
                "硬上限生效: " + f.memory().messages().size());
        assertEquals("latest", ((UserMessage) f.memory().messages().get(f.memory().messages().size() - 1)).singleText());
    }

    // ==================== 事故回归：工具输出必须计入 token 估算 ====================

    @Test
    void toolOutputsAndToolArgumentsCountTowardEstimate() {
        // 40 对工具调用/结果，参数 1500 字符、结果 3000 字符：真实体量 4.5 万 token。
        // 旧算法对工具结果只按类型名记 5 token、参数不计，估算不到 1500，24k 阈值永远够不着。
        List<ChatMessage> seed = toolRounds(40, 1_500, 3_000);
        assertTrue(AutoCompactingChatMemory.estimateTokens(seed) > 40_000,
                "估算应接近真实体量: " + AutoCompactingChatMemory.estimateTokens(seed));

        Db db = newDb(true);
        MemoryCheckpointStore store = newStore(db);
        // fixture 无窗口档案 → 走 FALLBACK_CONTEXT_WINDOW=256K 兜底（threshold 153600），
        // est 4.6 万不触发降级/阈值压缩；但增量 4.6 万 ≥ 自动增长门 2 万 → growth-gate 折叠。
        // 用 per-model 覆盖还原「小窗口档案」场景，验证工具输出体量触发占位降级：
        var overrides = new top.dddpeter.himate.memory.CompactionOverrides(24_000d, 34_000d, null, null);
        Fixture f = fixture("摘要", seed, store, 24_000);
        f.memory().setCompactionOverridesSupplier(() -> overrides);
        f.memory().add(UserMessage.from("继续"));

        List<String> phases = phases(f);
        assertTrue(phases.contains("degraded"), "大工具输出应触发降级占位: " + phases);
        // 降级只换正文本体（保留消息槽），不删条数——检查 token 水位降到安全值即可
        assertTrue(AutoCompactingChatMemory.estimateTokens(f.memory().messages()) < 30_000,
                "降级后 token 水位应压到 compactThreshold(24K) 附近: "
                        + AutoCompactingChatMemory.estimateTokens(f.memory().messages()));
        // 被降级的工具结果归档为 DEGRADE 检查点（messageCount 较小，可能只包含被降级的工具结果）
        assertFalse(store.list("test-session").isEmpty(), "应有检查点归档降级内容");
    }

    @Test
    void compactionFinishesBeforeAddReturnsAndNotifiesProgress() {
        List<ChatMessage> seed = bigHistory(6);
        Fixture f = fixture("摘要", seed, newStore(newDb(true)), 1);

        f.memory().add(UserMessage.from("新问题"));

        // add 返回时窗口已是折叠后的状态（同步：下一次模型请求拿到的就是小窗口）
        assertEquals(2 + AutoCompactingChatMemory.KEEP_RECENT, f.memory().messages().size());
        assertEquals(List.of("compacting", "compacted"), phases(f));
        AutoCompactingChatMemory.CompactionEvent done = f.events().get(1);
        assertEquals(seed.size() + 1, done.messageCount());
        assertEquals(f.memory().messages().size(), done.keptCount());
        assertEquals(1, done.checkpointSeq());
        assertTrue(done.estTokens() > done.estTokensAfter(), "折叠后估算 token 应显著下降");
    }

    @Test
    void compactedMessagesAreArchivedVerbatimAsCheckpoint() {
        List<ChatMessage> seed = bigHistory(6); // system + 12 条
        Db db = newDb(true);
        MemoryCheckpointStore store = newStore(db);
        Fixture f = fixture("这是摘要。", seed, store, 1);
        f.memory().add(UserMessage.from("新问题"));

        // system 之后的前 5 条被移出窗口折叠
        List<ChatMessage> expected = new ArrayList<>(seed.subList(1, 6));
        List<MemoryCheckpointStore.Checkpoint> list = store.list("test-session");
        assertEquals(1, list.size());
        assertEquals(MemoryCheckpointStore.KIND_COMPACT, list.get(0).kind());
        assertEquals(expected.size(), list.get(0).messageCount());
        assertEquals("这是摘要。", list.get(0).summary());
        // 原文可原样还原（反序列化后逐条相等、顺序不变）
        assertEquals(expected, store.messagesOf("test-session", 1));

        String summaryText = ((AiMessage) f.memory().messages().get(1)).text();
        assertTrue(summaryText.contains("检查点 #1"), "折叠块应指向检查点供回溯: " + summaryText);
        assertTrue(summaryText.contains("recallHistory"));
    }

    @Test
    void hardTrimAlsoArchivesDroppedMessages() {
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        for (int i = 0; i < AutoCompactingChatMemory.HARD_MAX_MESSAGES + 20; i++) {
            seed.add(UserMessage.from("m" + i));
        }
        Db db = newDb(true);
        MemoryCheckpointStore store = newStore(db);
        Fixture f = fixture(null, seed, store, 1); // 摘要失败：留下硬裁剪 + 失败诊断两个检查点
        f.memory().add(UserMessage.from("latest"));

        // 222 条裁到 ~192：UserMessage 受保护（保留最新 191 条），最旧的 30 条进检查点（无摘要），
        // 而不是静默丢弃；摘要失败的诊断另落一行 COMPACT_FAIL
        List<MemoryCheckpointStore.Checkpoint> list = store.list("test-session");
        assertEquals(2, list.size());
        assertEquals(MemoryCheckpointStore.KIND_HARD_TRIM, list.get(0).kind());
        assertEquals(30, list.get(0).messageCount());
        assertNull(list.get(0).summary());
        assertEquals("m0", ((UserMessage) store.messagesOf("test-session", 1).get(0)).singleText());
        assertEquals(MemoryCheckpointStore.KIND_COMPACT_FAIL, list.get(1).kind());
        assertTrue(list.get(1).summary().contains("摘要失败"));
    }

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

    @Test
    void hardTrimNeverDropsUserMessagesWhenUnderProtectBudget() {
        // UserMessage 永不整删（PLAN-CONTEXT-ANCHOR L1）：硬裁只吃非 user 消息——
        // 事故实证：第一刀裁掉的正是 13 token 的原始意图，目标从此蒸发
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        int users = 0;
        for (int i = 0; i < 70; i++) {
            seed.add(UserMessage.from("任务消息-u" + i));
            users++;
            ToolExecutionRequest req = ToolExecutionRequest.builder().id("t" + i).name("readFile")
                    .arguments("{}").build();
            seed.add(AiMessage.from(List.of(req)));
            seed.add(ToolExecutionResultMessage.from("t" + i, "readFile", "r" + "x".repeat(500)));
        }
        Db db = newDb(true);
        MemoryCheckpointStore store = newStore(db);
        Fixture f = fixture(null, seed, store, 1); // 摘要失败，走纯硬裁
        f.memory().add(UserMessage.from("latest"));

        List<ChatMessage> msgs = f.memory().messages();
        long userCount = msgs.stream().filter(m -> m instanceof UserMessage).count();
        assertEquals(users + 1, userCount, "全部 UserMessage（含新消息）都应保留");
        for (int i = 0; i < users; i++) {
            final int idx = i;
            assertTrue(msgs.stream().anyMatch(m -> m instanceof UserMessage um
                            && um.singleText().equals("任务消息-u" + idx)),
                    "UserMessage u" + idx + " 不应被裁掉");
        }
        // 被裁的非 user 消息照旧归档（HARD_TRIM），且不混入 UserMessage
        List<MemoryCheckpointStore.Checkpoint> list = store.list("test-session");
        MemoryCheckpointStore.Checkpoint trim = list.stream()
                .filter(c -> MemoryCheckpointStore.KIND_HARD_TRIM.equals(c.kind())).findFirst().orElseThrow();
        List<ChatMessage> archived = store.messagesOf("test-session", trim.seq());
        assertTrue(archived.stream().noneMatch(m -> m instanceof UserMessage), "归档里不应有 UserMessage");
        // 保留区内工具序列不破配对：每个 tool result 的请求 AiMessage 也在窗口里
        for (ChatMessage m : msgs) {
            if (m instanceof ToolExecutionResultMessage tr) {
                boolean found = msgs.stream().anyMatch(x -> x instanceof AiMessage am
                        && am.toolExecutionRequests().stream().anyMatch(r -> r.id() != null && r.id().equals(tr.id())));
                assertTrue(found, "tool result 孤儿：id=" + tr.id());
            }
        }
    }

    // ==================== 进行中任务保护（PLAN-LONG-TASK） ====================

    @Test
    void 当前回合从最后一条用户消息起强制保留() {
        // system + 多轮旧历史 + 当前轮（用户消息 + 工具对，生成中）：
        // 压缩只吃旧历史里落在摘要区的部分，当前轮的中间成果一条不进摘要区
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        for (int i = 0; i < 4; i++) {
            seed.add(UserMessage.from("OLD-U-" + i + "旧".repeat(2000)));
            seed.add(AiMessage.from("OLD-A-" + i + "旧".repeat(2000)));
        }
        seed.add(UserMessage.from("评审今天的代码修改"));
        List<ChatMessage> toolPairs = toolRounds(2, 0, 1000);
        seed.addAll(toolPairs.subList(1, toolPairs.size())); // 复用工具对构造，去掉 system 头
        Fixture f = fixture("旧历史摘要。", seed, newStore(newDb(true)), 1);

        f.memory().add(AiMessage.from("当前轮补充"));

        List<ChatMessage> msgs = f.memory().messages();
        String joined = msgs.stream().map(m -> {
            if (m instanceof UserMessage u) return u.singleText();
            if (m instanceof AiMessage a) return a.text() == null ? "" : a.text();
            if (m instanceof ToolExecutionResultMessage t) return t.text();
            return "";
        }).reduce("", String::concat);
        // 当前轮的中间成果原样保留（未进摘要区被吃掉）
        for (int i = 0; i < 2; i++) {
            assertTrue(joined.contains("MARKER-" + i), "当前轮工具结果 MARKER-" + i + " 应原样保留");
        }
        assertTrue(joined.contains("评审今天的代码修改"), "当前轮用户消息应原样保留");
        // 摘要区的旧历史被压缩（摘要 AiMessage 出现，最早两轮原文消失）
        assertInstanceOf(AiMessage.class, msgs.get(1), "摘要 AiMessage 紧随 system");
        assertFalse(joined.contains("OLD-U-0"), "摘要区旧历史应被压缩掉");
        assertFalse(joined.contains("OLD-A-1"), "摘要区旧历史应被压缩掉");
    }

    @Test
    void 摘要输入注入进行中任务文本() {
        List<ChatMessage> seed = bigHistory(6);
        Fixture f = fixture("这是摘要。", seed, newStore(newDb(true)), 1);
        f.memory().setCurrentTaskSupplier(() -> "评审今天 himate 的 7 个提交（进行到第 3 个）");

        f.memory().add(UserMessage.from("触发"));

        assertFalse(f.model().prompts.isEmpty());
        assertTrue(f.model().prompts.get(0).contains("评审今天 himate 的 7 个提交"),
                "摘要 prompt 应带进行中任务: " + f.model().prompts.get(0).substring(0, 200));
    }

    @Test
    void 摘要区过小时不调摘要模型() {
        // 当前轮强制保留把摘要区压得很薄（旧历史只有几十 token）：
        // 不值得一次 LLM 调用，等下轮再攒
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        seed.add(UserMessage.from("小旧历史"));
        seed.add(AiMessage.from("小旧回答"));
        seed.add(UserMessage.from("当前问题" + "大".repeat(4000)));
        Fixture f = fixture("摘要", seed, newStore(newDb(true)), 1);

        f.memory().add(AiMessage.from("补充"));

        assertEquals(0, f.model().prompts.size(), "摘要区过小时不应调用摘要模型");
        assertTrue(phases(f).isEmpty(), "不应发压缩事件");
    }

    @Test
    void failedSummaryBacksOffInsteadOfCallingModelOnEveryAdd() {
        List<ChatMessage> seed = bigHistory(6);
        Fixture f = fixture(null, seed, newStore(newDb(true)), 1);

        f.memory().add(UserMessage.from("第一条"));
        f.memory().add(UserMessage.from("第二条"));

        assertEquals(1, f.model().prompts.size(), "冷却期内不再调用摘要模型");
        assertEquals(seed.size() + 2, f.memory().messages().size(), "窗口保持不丢消息");
        assertEquals(List.of("compacting", "compaction_failed"), phases(f));
    }

    @Test
    void archiveFailureAbortsCompaction() {
        List<ChatMessage> seed = bigHistory(6);
        // 没建表的库：归档必然失败
        MemoryCheckpointStore broken = newStore(newDb(false));
        Fixture f = fixture("摘要", seed, broken, 1);

        f.memory().add(UserMessage.from("新问题"));

        // 宁可不压缩，也不能在没有检查点的情况下丢原文
        assertEquals(seed.size() + 1, f.memory().messages().size());
        assertEquals(List.of("compacting", "compaction_failed"), phases(f));
    }

    // ==================== 摘要输入 ====================

    @Test
    void summaryInputIncludesToolOutputsAndArguments() {
        List<ChatMessage> seed = toolRounds(5, 200, 2_000);
        Fixture f = fixture("摘要", seed, newStore(newDb(true)), 1);
        f.memory().add(UserMessage.from("继续"));

        // 12 条，保留区从调用1开始（结果1的请求必须同在保留区）：前 2 条（调用0、结果0）进摘要
        String prompt = f.model().prompts.get(0);
        assertTrue(prompt.contains("[调用工具 executeCommand]"), prompt);
        assertTrue(prompt.contains("ARGS-0"), "工具调用参数应进入摘要输入");
        assertTrue(prompt.contains("MARKER-0"), "工具输出应进入摘要输入");
        assertFalse(prompt.contains("MARKER-1"), "保留区内的消息不进摘要");
    }

    @Test
    void clarifyQuestionSurvivesCompactionWithItsAnswer() {
        // 原始粘滞场景：AI 澄清提问 → 用户答复 → 答复后长工具执行触发压缩。
        // 问答对不得拆开：提问/答复都不得进摘要（否则模型拿答复去配旧任务，答非所答）。
        // toolRounds 自带 system，勿再手动加（重复 system 会污染窗口）。
        // 工具对体量 ≥500 tok：首轮可折叠增量直接过 MIN_SUMMARY_REGION_TOKENS，
        // 避免「增量过小跳过 + SKIP_COOLDOWN_MS 冷却」在毫秒级测试里吞掉后续折叠。
        List<ChatMessage> seed = toolRounds(2, 2_000, 2_000);
        seed.add(AiMessage.from("用方案 A 还是方案 B？"));
        seed.add(UserMessage.from("用方案 B"));
        Fixture f = fixture("这是摘要。", seed, newStore(newDb(true)), 1);
        // 答复之后 AI 开始执行：6 对大体量工具消息，窗口增长把 Q/A 推出 recentStart(8 条)
        // 覆盖范围；后续折叠的 keepFrom 必须被 pending 问答链钳在 Q——否则 Q 进摘要、
        // A 留原文，模型拿答复去配旧任务，粘滞复现
        for (int i = 0; i < 6; i++) {
            f.memory().add(AiMessage.from(List.of(ToolExecutionRequest.builder().id("p" + i)
                    .name("executeCommand")
                    .arguments("{\"step\":\"p-" + i + "\"}" + "a".repeat(2_000)).build())));
            f.memory().add(ToolExecutionResultMessage.from("p" + i, "executeCommand",
                    "POST-" + i + "x".repeat(2_000)));
        }

        String allPrompts = String.join("\n", f.model().prompts);
        assertTrue(allPrompts.contains("MARKER-0"), "历史工具输出应被折叠进摘要");
        assertFalse(allPrompts.contains("用方案 A"), "澄清提问不得进摘要（问答对拆开会答非所答）");
        assertFalse(allPrompts.contains("用方案 B"), "用户答复不得进摘要");

        List<ChatMessage> msgs = f.memory().messages();
        assertTrue(msgs.stream().anyMatch(m -> m instanceof AiMessage ai
                && ai.text() != null && ai.text().contains("用方案 A")), "提问应在保留区");
        assertTrue(msgs.stream().anyMatch(m -> m instanceof UserMessage um
                && um.singleText().contains("用方案 B")), "答复应在保留区");
    }

    @Test
    void oversizedToolOutputIsCappedInSummaryInput() {
        List<ChatMessage> seed = toolRounds(5, 100, 50_000);
        Fixture f = fixture("摘要", seed, newStore(newDb(true)), 1);
        f.memory().add(UserMessage.from("继续"));

        String prompt = f.model().prompts.get(0);
        assertTrue(prompt.contains("[截断，共 50009 字符]"), prompt);
        assertTrue(prompt.length() < 10_000, "单条工具输出不能吃光摘要预算: " + prompt.length());
    }

    // ==================== 分块摘要 ====================

    /** system 之后 count 条 7000 字符的大消息（每条带标记 MSG-i）。 */
    private static List<ChatMessage> bigSingleMessages(int count) {
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(SystemMessage.from("sys"));
        for (int i = 0; i < count; i++) {
            msgs.add(UserMessage.from("MSG-" + i + " " + "大".repeat(7_000)));
        }
        return msgs;
    }

    @Test
    void oversizedRangeIsSummarizedInChunksCoveringOldestMessages() {
        // 旧区间 21 条 × 7000 字符 ≈ 14.7 万字符 > 单块预算 3 万 → 6 块，最旧的消息也要进摘要
        List<ChatMessage> seed = bigSingleMessages(28);
        Fixture f = fixture("摘要", seed, newStore(newDb(true)), 1);
        f.memory().add(UserMessage.from("触发"));

        assertEquals(6, f.model().prompts.size());
        // 并行分块下 prompts 顺序 = 线程完成顺序，不能靠索引断言覆盖范围
        assertTrue(f.model().prompts.stream().anyMatch(p -> p.contains("MSG-0 ")), "最旧的消息不能被静默丢弃");
        assertTrue(f.model().prompts.stream().anyMatch(p -> p.contains("MSG-20 ")));
        String summaryText = ((AiMessage) f.memory().messages().get(1)).text();
        assertTrue(summaryText.contains("〔第 6 段〕"), "多块摘要按段拼接: " + summaryText);
        // 整个旧区间仍完整归档
        assertEquals(21, newStore(newDb(true)).list("test-session").get(0).messageCount());
    }

    @Test
    void tooManyChunksKeepsFirstAndRecentChunks() {
        // 旧区间 60 条 → 15 块，超过上限 6 块：首块（含上一轮摘要）+ 最近 5 块进摘要，其余只归档
        List<ChatMessage> seed = bigSingleMessages(67);
        Fixture f = fixture("摘要", seed, newStore(newDb(true)), 1);
        f.memory().add(UserMessage.from("触发"));

        assertEquals(AutoCompactingChatMemory.MAX_SUMMARY_CHUNKS, f.model().prompts.size());
        assertTrue(f.model().prompts.stream().anyMatch(p -> p.contains("MSG-0 ")));
        assertTrue(f.model().prompts.stream().anyMatch(p -> p.contains("MSG-40 ")));
        String summaryText = ((AiMessage) f.memory().messages().get(1)).text();
        assertTrue(summaryText.contains("另有 9 段较早的对话未纳入摘要"), summaryText);
        assertEquals(60, newStore(newDb(true)).list("test-session").get(0).messageCount());
    }

    @Test
    void summaryCallTimesOutInsteadOfBlockingTheTurn() {
        ChatModel slow = new ChatModel() {
            @Override public String chat(String prompt) {
                try {
                    Thread.sleep(3_000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                return "迟到的摘要";
            }
        };
        List<ChatMessage> seed = bigHistory(6);
        AutoCompactingChatMemory.ModelProfileRef ref =
                new AutoCompactingChatMemory.ModelProfileRef(new top.dddpeter.himate.model.ModelProfile(), p -> slow);
        List<AutoCompactingChatMemory.CompactionEvent> events = new ArrayList<>();
        AutoCompactingChatMemory m = new AutoCompactingChatMemory(
                "test-session", r -> ref, 1, newStore(newDb(true)), events::add);
        m.summaryTimeoutMs = 200;
        m.bindStore(new InMemoryStore(seed));

        long start = System.currentTimeMillis();
        m.add(UserMessage.from("第一条"));

        assertTrue(System.currentTimeMillis() - start < 2_000, "超时后应很快返回，不能等模型睡醒");
        assertEquals(seed.size() + 1, m.messages().size(), "压缩失败窗口不动");
        assertEquals(List.of("compacting", "compaction_failed"), phases(new Fixture(m, null, null, events)));
    }

    @Test
    void textLengthMatchesFullTextWithoutBuildingTheString() {
        List<ChatMessage> samples = List.of(
                SystemMessage.from("sys"),
                UserMessage.from("带尾部空白  \n "),
                UserMessage.from(List.of(dev.langchain4j.data.message.TextContent.from("a\n"), dev.langchain4j.data.message.TextContent.from("  "))),
                AiMessage.from("回答"),
                AiMessage.from(List.of(ToolExecutionRequest.builder().id("t1").name("read_file").arguments("{\"k\":\"v\"}").build())),
                ToolExecutionResultMessage.from("t1", "read_file", "result\nwith\nlines"));
        for (ChatMessage m : samples) {
            assertEquals(ChatMessageText.fullText(m).length(), ChatMessageText.textLength(m), m.toString());
        }
    }

    // ==================== 阈值挂钩模型窗口 / 摘要流式 / 空转收口 ====================

    @Test
    void 窗口远小于模型窗口时不压缩_阈值挂钩contextWindow() {
        // bigHistory(2) ≈ 1.6 万 tok：低于窗口阈值（10 万×0.6=6 万），也低于自动增长门
        // （min(6万×0.5=3万, 8万封顶, max(2万, 6万×0.08=4800))=2 万）——窗口远低于模型窗口时不该有任何驱逐动作；
        // 若兜底阈值 1 生效则必触发，故本用例同时验证阈值挂钩 contextWindow 而非兜底值
        List<ChatMessage> seed = bigHistory(2);
        var profile = new top.dddpeter.himate.model.ModelProfile();
        profile.setContextWindow(100_000L);
        Fixture f = fixture(profile, "摘要", seed, newStore(newDb(true)), 1);

        f.memory().add(UserMessage.from("新问题"));

        assertEquals(0, f.streaming().prompts.size(), "窗口 < contextWindow×0.6 且增量 < 增长门不应触发折叠");
        assertEquals(seed.size() + 1, f.memory().messages().size(), "窗口不动");
        assertTrue(phases(f).isEmpty());
    }

    @Test
    void 大窗口增长门按窗口比例放大_1M窗增量4万4不折_超5万才折() {
        // 1M 窗 → 阈值 62.9 万 → 自动门 min(31.4万, 8万封顶, max(2万, 62.9万×0.08≈5万)) ≈ 5 万。
        // 旧公式（写死 2 万门）下 4.4 万增量必折——大窗模型不再每 2 万 tok 折一次。
        // 保留区吃最近 8 条：rounds=9 时增量 = 18+1-8 = 11 条 ≈ 4.4 万 tok
        var profile = new top.dddpeter.himate.model.ModelProfile();
        profile.setContextWindow(1_048_576L);
        Fixture f = fixture(profile, "摘要", bigHistory(9), newStore(newDb(true)), 1);
        f.memory().add(UserMessage.from("新问题"));
        assertTrue(phases(f).isEmpty(), "增量 4.4 万 < 门 5 万不应折叠");

        // rounds=11：增量 = 22+1-8 = 15 条 ≈ 6 万 tok ≥ 门 → 折叠
        Fixture f2 = fixture(profile, "摘要", bigHistory(11), newStore(newDb(true)), 1);
        f2.memory().add(UserMessage.from("新问题"));
        assertEquals(List.of("compacting", "compacted"), phases(f2), "增量 6 万 ≥ 门 5 万应折叠");
    }

    @Test
    void 小窗口增长门保底2万不变_100K窗增量2万8即折() {
        // 100K 窗 → 阈值 6 万 → 自动门 max(2万保底, 6万×0.08=4800)=2 万：窗口比例不能把小窗门压得过小。
        // rounds=7：增量 = 14+1-8 = 7 条 ≈ 2.8 万 tok ≥ 保底门 → 折叠（旧公式同折，行为不变）
        var profile = new top.dddpeter.himate.model.ModelProfile();
        profile.setContextWindow(100_000L);
        Fixture f = fixture(profile, "摘要", bigHistory(7), newStore(newDb(true)), 1);

        f.memory().add(UserMessage.from("新问题"));

        assertEquals(List.of("compacting", "compacted"), phases(f), "增量 2.8 万 ≥ 保底门 2 万应折叠");
    }

    @Test
    void 超大窗口增长门8万封顶_4M窗增量7万6不折_超8万才折() {
        // 4M 窗 → 阈值 251 万 → 自动门 min(125.8万, 8万封顶, max(2万, 201万)) = 8 万：
        // 门不能随窗口无限放大——单次摘要块预算（MAX_SUMMARY_CHUNKS×SUMMARY_INPUT_CHARS ≈ 18 万字符）兕不住。
        // rounds=13：增量 = 26+1-8 = 19 条 ≈ 7.6 万 tok；rounds=14：增量 21 条 ≈ 8.4 万 tok
        var profile = new top.dddpeter.himate.model.ModelProfile();
        profile.setContextWindow(4_194_304L);
        Fixture f = fixture(profile, "摘要", bigHistory(13), newStore(newDb(true)), 1);
        f.memory().add(UserMessage.from("新问题"));
        assertTrue(phases(f).isEmpty(), "增量 7.6 万 < 封顶门 8 万不应折叠");

        Fixture f2 = fixture(profile, "摘要", bigHistory(14), newStore(newDb(true)), 1);
        f2.memory().add(UserMessage.from("新问题"));
        assertEquals(List.of("compacting", "compacted"), phases(f2), "增量 8.4 万 ≥ 封顶门 8 万应折叠");
    }

    // 摘要专用档案三级链已删除（2026-12-12）：压缩摘要恒跟随会话主模型，
    // 相关两个用例（档案解析失败回退/优先专用档案）随之移除

    @Test
    void 大增量摘要字数上限8000_与增长门联动() {
        // 1M 窗（门 5 万）+ 增量 6 万 tok：旧上限 3000 字保留率仅 6%，8000 上限 → 16%
        var profile = new top.dddpeter.himate.model.ModelProfile();
        profile.setStreaming(false);
        profile.setContextWindow(1_048_576L);
        Fixture f = fixture(profile, "摘要", bigHistory(11), newStore(newDb(true)), 1);

        f.memory().add(UserMessage.from("新问题"));

        assertEquals(List.of("compacting", "compacted"), phases(f));
        assertTrue(f.model().prompts.stream().anyMatch(p ->
                        p.contains("不超过 " + AutoCompactingChatMemory.SUMMARY_MAX_CHARS + " 字")),
                "摘要指令应放宽到 8000 字");
    }

    @Test
    void 小窗口按contextWindow比例触发压缩_兜底阈值不遮蔽() {
        List<ChatMessage> seed = bigHistory(6); // CJK 感知估算 ≈4.8 万 token
        var profile = new top.dddpeter.himate.model.ModelProfile();
        profile.setContextWindow(10_000L); // 有效阈值 = 6000，兜底 24000 若生效则压不着
        Fixture f = fixture(profile, "摘要", seed, newStore(newDb(true)), 24_000);

        f.memory().add(UserMessage.from("新问题"));

        assertEquals(1, f.streaming().prompts.size(), "contextWindow×0.6 应生效");
        assertEquals(List.of("compacting", "compacted"), phases(f));
    }

    @Test
    void 摘要优先走流式模型_同步不被调用() {
        List<ChatMessage> seed = bigHistory(6);
        Fixture f = fixture(new top.dddpeter.himate.model.ModelProfile(), "流式摘要", seed,
                newStore(newDb(true)), 1); // streaming 未设置 → 默认启用

        f.memory().add(UserMessage.from("新问题"));

        assertEquals(1, f.streaming().prompts.size(), "摘要应优先走流式（GLM 同步大输入必超时）");
        assertEquals(0, f.model().prompts.size(), "同步模型不应被调用");
        assertEquals(List.of("compacting", "compacted"), phases(f));
        assertTrue(((AiMessage) f.memory().messages().get(1)).text().contains("流式摘要"));
    }

    @Test
    void 档案关闭流式时摘要回退同步() {
        List<ChatMessage> seed = bigHistory(6);
        var profile = new top.dddpeter.himate.model.ModelProfile();
        profile.setStreaming(false);
        Fixture f = fixture(profile, "同步摘要", seed, newStore(newDb(true)), 1);

        f.memory().add(UserMessage.from("新问题"));

        assertEquals(1, f.model().prompts.size(), "关流式档案应回退同步摘要");
        assertEquals(0, f.streaming().prompts.size());
        assertEquals(List.of("compacting", "compacted"), phases(f));
    }

    @Test
    void 摘要区只剩历史摘要时跳过不再调模型() {
        String longSummary = "摘".repeat(2500); // ≈633 tok ≥ 500 防抖线，确保走到「仅旧摘要」判定
        List<ChatMessage> seed = bigHistory(6);
        Fixture f = fixture(new top.dddpeter.himate.model.ModelProfile(), longSummary, seed,
                newStore(newDb(true)), 1);

        f.memory().add(UserMessage.from("新问题")); // 第一次：真实压缩
        f.memory().add(UserMessage.from("再问"));   // 第二次：摘要区只剩摘要 → 跳过

        assertEquals(1, f.streaming().prompts.size(), "不应再次调用摘要模型（反复摘要摘要=空烧）");
        assertEquals(List.of("compacting", "compacted"), phases(f), "第二次不发生压缩");
        assertTrue(f.memory().noCompactBeforeAt > System.currentTimeMillis(), "跳过应置防抖冷却");
    }

    @Test
    void 摘要失败指数退避间隔递增() {
        List<ChatMessage> seed = bigHistory(6);
        Fixture f = fixture(null, seed, newStore(newDb(true)), 1); // 流式返回空 → 摘要失败

        long t1 = System.currentTimeMillis();
        f.memory().add(UserMessage.from("第一条"));
        long backoff1 = f.memory().noCompactBeforeAt - t1;
        assertTrue(backoff1 >= 59_000 && backoff1 <= 61_500, "首次失败冷却≈60s: " + backoff1);

        f.memory().noCompactBeforeAt = 0; // 模拟冷却过期
        long t2 = System.currentTimeMillis();
        f.memory().add(UserMessage.from("第二条"));
        long backoff2 = f.memory().noCompactBeforeAt - t2;
        assertTrue(backoff2 >= 119_000 && backoff2 <= 121_500, "第二次失败冷却≈120s: " + backoff2);

        f.memory().noCompactBeforeAt = 0;
        long t3 = System.currentTimeMillis();
        f.memory().add(UserMessage.from("第三条"));
        long backoff3 = f.memory().noCompactBeforeAt - t3;
        assertTrue(backoff3 >= 239_000 && backoff3 <= 241_500, "第三次失败冷却≈240s: " + backoff3);
        assertEquals(3, f.model().prompts.size(), "每次冷却过期后才再试一次（关流式档案走同步 fake）");
    }

    @Test
    void 摘要区增量不足时不重打摘要() {
        // 10 对 300 字消息（CJK 感知估算每条 ≈308 tok）：首次压缩后，摘要区只滑入 ~308 tok（<500 增量线）
        // → 即使成功冷却已过期，也不为几条小消息重打摘要
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        String body = "字".repeat(300);
        for (int i = 0; i < 10; i++) {
            seed.add(UserMessage.from("U" + i + body));
            seed.add(AiMessage.from("A" + i + body));
        }
        Fixture f = fixture("摘要", seed, newStore(newDb(true)), 1);

        f.memory().add(UserMessage.from("新问题")); // 首次压缩
        f.memory().noCompactBeforeAt = 0;            // 模拟成功冷却过期
        f.memory().add(UserMessage.from("再问"));    // 摘要区仅滑入一条 ~258 tok

        assertEquals(1, f.model().prompts.size(), "增量 <500 tok 不应重打摘要");
        assertEquals(List.of("compacting", "compacted"), phases(f), "第二次不发生压缩");
    }

    // ==================== 占位降级 / CJK 估算 / 部分摘要（PLAN-CONTEXT-ANCHOR） ====================

    @Test
    void cjk文本token估算高于同长ascii且纯ascii与旧算法一致() {
        String cjk = "测试内容".repeat(100);           // 400 个汉字
        String ascii = "abcd".repeat(100);             // 400 个 ASCII 字符
        int cjkTokens = ChatMessageText.tokensOf(cjk);
        int asciiTokens = ChatMessageText.tokensOf(ascii);
        assertTrue(cjkTokens >= 400, "CJK 按 ~1 token/字（保守高估）: " + cjkTokens);
        assertTrue(asciiTokens <= 120, "ASCII 按 4 字符 1 token: " + asciiTokens);
        assertTrue(cjkTokens > asciiTokens * 2, "同字符数下中文估算必须显著高于英文");
        // 纯 ASCII 与旧算法（length/4，逐部件取整）基本一致——不惊扰既有阈值行为
        ChatMessage m = ToolExecutionResultMessage.from("t1", "read_file", ascii);
        assertTrue(Math.abs(ChatMessageText.tokenEstimate(m) - ChatMessageText.textLength(m) / 4) <= 3,
                "ASCII 估算应与旧算法等价: " + ChatMessageText.tokenEstimate(m) + " vs " + ChatMessageText.textLength(m) / 4);
    }

    /** 带窗口档案的装配（触发占位降级用）；窗口 1 万 → 阈值 6000 / 降级线 8500；增长门置无穷大隔离折叠机制。 */
    private static Fixture windowedFixture(String summary, List<ChatMessage> seed, MemoryCheckpointStore store) {
        var profile = new top.dddpeter.himate.model.ModelProfile();
        profile.setStreaming(false);
        profile.setContextWindow(10_000L);
        FakeSummaryModel model = new FakeSummaryModel(summary);
        FakeStreamingModel streaming = new FakeStreamingModel(summary);
        UnaryOperator<AutoCompactingChatMemory.ModelProfileRef> supplier =
                ref -> new AutoCompactingChatMemory.ModelProfileRef(profile, p -> model, p -> streaming);
        List<AutoCompactingChatMemory.CompactionEvent> events = new ArrayList<>();
        AutoCompactingChatMemory m = new AutoCompactingChatMemory("test-session", supplier, 1,
                Double.POSITIVE_INFINITY, store, events::add);
        m.bindStore(new InMemoryStore(seed));
        return new Fixture(m, model, streaming, events);
    }

    @Test
    void 估算越过降级线时旧工具输出被占位降级() {
        // 30 对工具结果（每条 ≈393 tok，总计 ≈1.2 万 tok）越过降级线 8500：
        // 占位降级一次降够到阈值 6000 以下；消息槽保留、原文进 DEGRADE 检查点
        List<ChatMessage> seed = toolRounds(30, 10, 1_500);
        Db db = newDb(true);
        MemoryCheckpointStore store = newStore(db);
        Fixture f = windowedFixture("摘要", seed, store);
        f.memory().add(UserMessage.from("新任务"));

        List<ChatMessage> msgs = f.memory().messages();
        assertEquals(seed.size() + 1, msgs.size(), "占位降级保留消息槽（配对不破）");
        long placeholders = msgs.stream().filter(m -> m instanceof ToolExecutionResultMessage tr
                && AutoCompactingChatMemory.isDegraded(tr)).count();
        assertTrue(placeholders >= 10, "应有一批工具输出被占位: " + placeholders);
        assertTrue(AutoCompactingChatMemory.estimateTokens(msgs) < 6_000, "降级后应低于压缩阈值");
        // 占位文本本身即 tombstone：带检查点号与 recallHistory 指引
        String firstPlaceholder = msgs.stream().filter(m -> m instanceof ToolExecutionResultMessage tr
                && AutoCompactingChatMemory.isDegraded(tr)).map(m -> ((ToolExecutionResultMessage) m).text())
                .findFirst().orElseThrow();
        assertTrue(firstPlaceholder.contains("检查点 #1"), firstPlaceholder);
        assertTrue(firstPlaceholder.contains("recallHistory"), firstPlaceholder);
        // 原文完整归档为 DEGRADE 检查点，可反序列化还原
        List<MemoryCheckpointStore.Checkpoint> list = store.list("test-session");
        assertEquals(1, list.size());
        assertEquals(MemoryCheckpointStore.KIND_DEGRADE, list.get(0).kind());
        assertTrue(store.messagesOf("test-session", 1).stream()
                .anyMatch(m -> m instanceof ToolExecutionResultMessage tr && tr.text().contains("MARKER-0")),
                "原文应整段进检查点");
        // 降级后 est 低于阈值 → 不再触发摘要压缩
        assertEquals(List.of("degraded"), phases(f));
    }

    @Test
    void 当前回合与新用户消息不被占位降级() {
        // 当前回合（最后一条 UserMessage 之后）的工具结果不进候选；UserMessage 全保留。
        // add 的是工具结果（模拟 agent 循环中途）：当前回合生成中新产出的结果必须原样在窗
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        String body = "x".repeat(1_500);
        for (int i = 0; i < 20; i++) {
            seed.add(UserMessage.from("旧任务-" + i));
            ToolExecutionRequest req = ToolExecutionRequest.builder().id("t" + i).name("readFile")
                    .arguments("{}").build();
            seed.add(AiMessage.from(List.of(req)));
            seed.add(ToolExecutionResultMessage.from("t" + i, "readFile", "r" + body));
        }
        // 当前回合：UserMessage + 大工具结果（新产出，必须原样保留）
        ToolExecutionRequest curReq = ToolExecutionRequest.builder().id("cur").name("readFile").arguments("{}").build();
        seed.add(UserMessage.from("当前任务"));
        seed.add(AiMessage.from(List.of(curReq)));
        seed.add(ToolExecutionResultMessage.from("cur", "readFile", "当前产出-" + body));

        Fixture f = windowedFixture("摘要", seed, newStore(newDb(true)));
        f.memory().add(ToolExecutionResultMessage.from("extra", "readFile", "新到结果"));

        List<ChatMessage> msgs = f.memory().messages();
        assertTrue(msgs.stream().anyMatch(m -> m instanceof ToolExecutionResultMessage tr
                && tr.text().startsWith("当前产出-")), "当前回合的工具结果必须原样保留");
        assertTrue(msgs.stream().anyMatch(m -> m instanceof ToolExecutionResultMessage tr
                && tr.text().equals("新到结果")), "刚 add 的消息必须原样保留");
        for (int i = 0; i < 20; i++) {
            final int idx = i;
            assertTrue(msgs.stream().anyMatch(m -> m instanceof UserMessage um
                    && um.singleText().equals("旧任务-" + idx)), "UserMessage 永不被占位/裁剪");
        }
    }

    @Test
    void 超大单条工具结果进窗当刻截断并归档原文() {
        // 2026-12-12 事故：loadImage 返回 2.25MB base64 data URL 作为一条 tool result 进窗
        // ≈56 万 token。必须在进窗当刻按预算截断（原文归档可 recallHistory），不能等压缩/降级。
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        seed.add(UserMessage.from("看图"));
        Db db = newDb(true);
        MemoryCheckpointStore store = newStore(db);
        Fixture f = windowedFixture("摘要", seed, store);
        String huge = "data:image/png;base64," + "A".repeat(30_000);

        f.memory().add(ToolExecutionResultMessage.from("img", "loadImage", huge));

        List<ChatMessage> msgs = f.memory().messages();
        ToolExecutionResultMessage tr = (ToolExecutionResultMessage) msgs.get(msgs.size() - 1);
        // 窗口 1 万 → 单条预算 max(8000, min(128K, 2000)) = 8000 字符
        assertTrue(tr.text().length() <= 8_000, "单条结果必须压回窗口预算: " + tr.text().length());
        assertTrue(tr.text().contains("输出过长已截断"), "截断要有标注");
        assertTrue(tr.text().contains("recallHistory"), "截断必须带召回入口");
        assertTrue(tr.text().contains("检查点 #"), "原文归档后要给出检查点号");
        // 原文完整进 DEGRADE 检查点，可反序列化还原
        List<MemoryCheckpointStore.Checkpoint> list = store.list("test-session");
        assertEquals(1, list.size());
        assertEquals(MemoryCheckpointStore.KIND_DEGRADE, list.get(0).kind());
        assertTrue(store.messagesOf("test-session", list.get(0).seq()).stream()
                        .anyMatch(m -> m instanceof ToolExecutionResultMessage r && r.text().length() > 30_000),
                "原文应整段进检查点");
    }

    @Test
    void 当前回合自身撑爆窗口时除最新结果外紧急降级() {
        // 一个回合里连读多张大图（当前回合没有旧回合候选可降）：planDegrade 的「当前回合不动」
        // 约束会让窗口无路可退，必须兜底到紧急降级——保留最新一条（本轮正要消化），其余占位。
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        seed.add(UserMessage.from("当前任务"));
        for (int i = 0; i < 30; i++) {
            ToolExecutionRequest req = ToolExecutionRequest.builder().id("c" + i).name("loadImage")
                    .arguments("{}").build();
            seed.add(AiMessage.from(List.of(req)));
            seed.add(ToolExecutionResultMessage.from("c" + i, "loadImage",
                    "data:image/png;base64," + "A".repeat(1_400)));
        }
        Db db = newDb(true);
        MemoryCheckpointStore store = newStore(db);
        Fixture f = windowedFixture("摘要", seed, store);

        f.memory().add(ToolExecutionResultMessage.from("newest", "loadImage", "最新一张图的结果"));

        List<ChatMessage> msgs = f.memory().messages();
        assertTrue(msgs.stream().anyMatch(m -> m instanceof ToolExecutionResultMessage tr
                && tr.text().equals("最新一张图的结果")), "最新一条必须原样保留");
        long placeholders = msgs.stream().filter(m -> m instanceof ToolExecutionResultMessage tr
                && AutoCompactingChatMemory.isDegraded(tr)).count();
        assertTrue(placeholders >= 10, "当前回合的旧结果应被紧急占位: " + placeholders);
        assertTrue(AutoCompactingChatMemory.estimateTokens(msgs) < 6_000, "紧急降级后应回到压缩阈值以下");
        assertEquals(MemoryCheckpointStore.KIND_DEGRADE, store.list("test-session").get(0).kind(),
                "紧急降级的原文必须归档");
    }

    @Test
    void 恢复存量超大工具结果时按预算截断并归档() {
        // 老版本已落盘的大图 base64：加载即修复，否则坏会话每次恢复都带着同一个爆点
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        seed.add(UserMessage.from("看图"));
        seed.add(AiMessage.from(List.of(ToolExecutionRequest.builder().id("old").name("loadImage")
                .arguments("{}").build())));
        seed.add(ToolExecutionResultMessage.from("old", "loadImage",
                "data:image/png;base64," + "A".repeat(50_000)));
        Db db = newDb(true);
        MemoryCheckpointStore store = newStore(db);

        Fixture f = windowedFixture("摘要", seed, store);   // bindStore 内完成修复

        ToolExecutionResultMessage tr = (ToolExecutionResultMessage) f.memory().messages().get(3);
        assertTrue(tr.text().length() <= 8_000, "恢复时撤到窗口预算内: " + tr.text().length());
        assertTrue(tr.text().contains("检查点 #"), "原文归档后给出检查点号");
        assertEquals(MemoryCheckpointStore.KIND_DEGRADE, store.list("test-session").get(0).kind());
    }

    @Test
    void 降级线之下的窗口不触发占位降级() {
        List<ChatMessage> seed = toolRounds(3, 10, 1_500); // ≈1200 tok，远低于降级线 8500
        Fixture f = windowedFixture(null, seed, newStore(newDb(true)));

        f.memory().add(UserMessage.from("正常消息"));

        assertTrue(phases(f).isEmpty(), "降级线之下不该有任何驱逐动作");
        assertEquals(seed.size() + 1, f.memory().messages().size());
    }

    @Test
    void 流式摘要超时采用已回流的部分文本() {
        // 流式模型吐出 300 个汉字后挂死：超时不再全盘作废，部分摘要 + 检查点指引入窗
        var partialModel = new dev.langchain4j.model.chat.StreamingChatModel() {
            @Override public void chat(dev.langchain4j.model.chat.request.ChatRequest request,
                                       dev.langchain4j.model.chat.response.StreamingChatResponseHandler handler) {
                handler.onPartialResponse("部分".repeat(150));
                // 不回调 onCompleteResponse：模拟网关挂死
            }
        };
        var profile = new top.dddpeter.himate.model.ModelProfile(); // streaming 默认启用
        UnaryOperator<AutoCompactingChatMemory.ModelProfileRef> supplier =
                ref -> new AutoCompactingChatMemory.ModelProfileRef(profile, p -> new FakeSummaryModel("不应被调"),
                        p -> partialModel);
        List<ChatMessage> seed = bigHistory(6);
        AutoCompactingChatMemory m = new AutoCompactingChatMemory(
                "test-session", supplier, 1, newStore(newDb(true)), events -> {});
        m.summaryTimeoutMs = 300;
        m.bindStore(new InMemoryStore(seed));

        m.add(UserMessage.from("新问题"));

        String summaryText = ((AiMessage) m.messages().get(1)).text();
        assertTrue(summaryText.contains("部分".repeat(50)), "部分摘要应入窗: " + summaryText.substring(0, 100));
        assertTrue(summaryText.contains("摘要因超时不完整"), "部分摘要应带不完整标注");
        assertTrue(summaryText.contains("recallHistory"), "部分摘要应带检查点指引");
        assertEquals(2 + AutoCompactingChatMemory.KEEP_RECENT, m.messages().size(), "压缩正常写回");
    }

    // ==================== 已读保护（readFile 效率治理） ====================

    /** system + count 对 readFile 工具调用/结果。 */
    private static List<ChatMessage> readFileRounds(int count, int resultChars) {
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(SystemMessage.from("sys"));
        for (int i = 0; i < count; i++) {
            ToolExecutionRequest req = ToolExecutionRequest.builder().id("t" + i).name("readFile")
                    .arguments("{\"path\":\"f" + i + ".java\"}").build();
            msgs.add(AiMessage.from(List.of(req)));
            msgs.add(ToolExecutionResultMessage.from("t" + i, "readFile",
                    "MARKER-" + i + " " + "x".repeat(resultChars)));
        }
        return msgs;
    }

    @Test
    void 窗口内读过文件时readFile结果不被占位降级() {
        List<ChatMessage> seed = readFileRounds(30, 1_500);
        Db db = newDb(true);
        MemoryCheckpointStore store = newStore(db);
        Fixture f = windowedFixture("摘要", seed, store);
        f.memory().setRecentReadProbe(() -> true);
        f.memory().add(UserMessage.from("新任务"));

        long placeholders = f.memory().messages().stream().filter(m -> m instanceof ToolExecutionResultMessage tr
                && AutoCompactingChatMemory.isDegraded(tr)).count();
        assertEquals(0, placeholders, "保护窗口内的 readFile 结果不被占位降级（降级会逼模型重读）。"
                + "摘要式压缩按设计仍可能收走（有 recallHistory 归档兜底），此处只约束降级路径");
    }

    @Test
    void 探针为假时readFile结果照常降级() {
        List<ChatMessage> seed = readFileRounds(30, 1_500);
        Db db = newDb(true);
        MemoryCheckpointStore store = newStore(db);
        Fixture f = windowedFixture("摘要", seed, store);
        f.memory().setRecentReadProbe(() -> false);
        f.memory().add(UserMessage.from("新任务"));

        long placeholders = f.memory().messages().stream().filter(m -> m instanceof ToolExecutionResultMessage tr
                && AutoCompactingChatMemory.isDegraded(tr)).count();
        assertTrue(placeholders >= 10, "无保护时应正常占位降级: " + placeholders);
    }

    @Test
    void 探针抛错按无保护处理不阻断降级() {
        List<ChatMessage> seed = readFileRounds(30, 1_500);
        Fixture f = windowedFixture("摘要", seed, newStore(newDb(true)));
        f.memory().setRecentReadProbe(() -> { throw new IllegalStateException("boom"); });
        f.memory().add(UserMessage.from("新任务"));

        long placeholders = f.memory().messages().stream().filter(m -> m instanceof ToolExecutionResultMessage tr
                && AutoCompactingChatMemory.isDegraded(tr)).count();
        assertTrue(placeholders >= 10, "探针异常不得阻断降级: " + placeholders);
    }

    @Test
    void manualCompactBypassesThresholdAndCooldown() {
        MemoryCheckpointStore store = newStore(newDb(true));
        // 增长门置无穷大隔离折叠机制：阈值 10 万远超窗口体量 → 自动压缩永不触发，手动照常
        List<ChatMessage> seed = bigHistory(6);
        var profile = new top.dddpeter.himate.model.ModelProfile();
        profile.setStreaming(false);
        FakeSummaryModel model = new FakeSummaryModel("这是摘要。");
        UnaryOperator<AutoCompactingChatMemory.ModelProfileRef> supplier =
                ref -> new AutoCompactingChatMemory.ModelProfileRef(profile, p -> model, p -> new FakeStreamingModel("s"));
        List<AutoCompactingChatMemory.CompactionEvent> events = new ArrayList<>();
        AutoCompactingChatMemory m = new AutoCompactingChatMemory("test-session", supplier, 100_000,
                Double.POSITIVE_INFINITY, store, events::add);
        m.bindStore(new InMemoryStore(seed));
        Fixture f = new Fixture(m, model, null, events);
        f.memory().add(UserMessage.from("保持窗口形状"));
        List<String> before = phases(f);
        assertTrue(before.isEmpty(), "高阈值下不应有自动压缩事件: " + before);

        var outcome = f.memory().compactNow();

        assertEquals(AutoCompactingChatMemory.CompactOutcome.COMPACTED, outcome);
        assertEquals(1, f.model().prompts.size(), "手动触发应打一次摘要");
        List<ChatMessage> msgs = f.memory().messages();
        assertTrue(msgs.get(1) instanceof AiMessage ai && ai.text().contains("检查点 #1"),
                "手动压缩后窗口应以摘要开头: " + msgs.get(1));
        assertTrue(phases(f).contains("compacted"), "进度事件应照常推送: " + phases(f));
        assertTrue(store.list("test-session").stream().anyMatch(c -> "COMPACT".equals(c.kind())),
                "检查点应归档");
    }

    @Test
    void manualCompactTooThinWindowReturnsNothing() {
        MemoryCheckpointStore store = newStore(newDb(true));
        Fixture f = fixture("这是摘要。", bigHistory(1), store, 1); // system + 2 条 ≤ KEEP_RECENT/2

        var outcome = f.memory().compactNow();

        assertEquals(AutoCompactingChatMemory.CompactOutcome.NOTHING_TO_COMPACT, outcome);
        assertTrue(f.model().prompts.isEmpty(), "无可压缩内容不得空烧摘要模型");
        assertEquals(3, f.memory().messages().size(), "窗口不应变化");
    }

    @Test
    void manualCompactBypassesSuccessCooldownAndIncrementDebounce() {
        MemoryCheckpointStore store = newStore(newDb(true));
        Fixture f = fixture("这是摘要。", bigHistory(6), store, 1);
        assertEquals(AutoCompactingChatMemory.CompactOutcome.COMPACTED, f.memory().compactNow());
        // 首压后立刻补大消息：自动路径会被成功冷却+增量防抖双双拦住，手动必须照常压
        String body = "补充".repeat(2000);
        f.memory().add(UserMessage.from("补充一" + body));
        f.memory().add(UserMessage.from("补充二" + body));

        var outcome = f.memory().compactNow();

        assertEquals(AutoCompactingChatMemory.CompactOutcome.COMPACTED, outcome,
                "手动触发应绕过冷却与增量防抖");
        assertEquals(2, f.model().prompts.size(), "两次手动触发各打一次摘要");
    }

    @Test
    void manualCompactFailureReturnsFailedAndKeepsWindow() {
        MemoryCheckpointStore store = newStore(newDb(true));
        List<ChatMessage> seed = bigHistory(6);
        Fixture f = fixture("", seed, store, 1); // 摘要模型返回空 → 压缩失败

        var outcome = f.memory().compactNow();

        assertEquals(AutoCompactingChatMemory.CompactOutcome.FAILED, outcome);
        assertEquals(seed.size(), f.memory().messages().size(), "失败时窗口不裁剪");
        assertTrue(phases(f).contains("compaction_failed"), "失败事件应推送: " + phases(f));
        assertTrue(store.list("test-session").stream().anyMatch(c -> "COMPACT_FAIL".equals(c.kind())),
                "失败应落 COMPACT_FAIL 检查点");
    }

    /** 慢响应同步模型：模拟摘要调用长时间不回（验证停止让路的切片轮询能中断死等）。 */
    static class SlowSummaryModel implements ChatModel {
        @Override public String chat(String prompt) {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "这句永远等不到。";
        }
    }

    /** 自定义同步模型的装配（验证停止让路用；其余同 fixture）。 */
    private static Fixture fixtureWithSyncModel(ChatModel syncModel, List<ChatMessage> seed,
                                                MemoryCheckpointStore store) {
        top.dddpeter.himate.model.ModelProfile profile = new top.dddpeter.himate.model.ModelProfile();
        profile.setStreaming(false);
        UnaryOperator<AutoCompactingChatMemory.ModelProfileRef> supplier =
                ref -> new AutoCompactingChatMemory.ModelProfileRef(profile, p -> syncModel, p -> new FakeStreamingModel("s"));
        List<AutoCompactingChatMemory.CompactionEvent> events = new ArrayList<>();
        AutoCompactingChatMemory m = new AutoCompactingChatMemory("test-session-stop", supplier, 1, store, events::add);
        m.bindStore(new InMemoryStore(seed));
        return new Fixture(m, null, null, events);
    }

    @Test
    void compactionSkipsEntirelyWhenSessionStopped() {
        Fixture f = fixture("这是摘要。", bigHistory(6), newStore(newDb(true)), 1);
        f.memory().setStopCheck(() -> true);

        f.memory().add(UserMessage.from("新问题"));

        assertTrue(phases(f).isEmpty(), "叫停会话的回合不触发压缩: " + phases(f));
        assertEquals(0, f.model().prompts.size(), "不发起摘要调用");
    }

    @Test
    void compactionYieldsMidAwaitWhenStoppedWithoutBackoffPenalty() {
        Fixture f = fixtureWithSyncModel(new SlowSummaryModel(), bigHistory(6), newStore(newDb(true)));
        AtomicInteger probes = new AtomicInteger();
        // 探针序号：入口检查(1)与块间检查(2)放行，等待切片(3+)视为已叫停 → 摘要等待中途让路
        f.memory().setStopCheck(() -> probes.incrementAndGet() >= 3);

        f.memory().add(UserMessage.from("新问题"));

        assertTrue(phases(f).contains("compacting"), "压缩开工事件已发: " + phases(f));
        assertFalse(phases(f).contains("compaction_failed"), "让路不算压缩失败（无退避事件）: " + phases(f));

        // 解除叫停后立即再压：无退避冷却拖累，一次成功 → 证明让路没走失败路径
        f.memory().setStopCheck(() -> false);
        f.memory().add(UserMessage.from("解除叫停后再试"));
        assertTrue(phases(f).contains("compacted"), "解除叫停后压缩立即可用: " + phases(f));
    }

    @Test
    void add循环墙AiMessage原样入记忆() {
        // 2026-12-12 砍除内容检测后的口径：循环防护收敛到结构层（输出上限有界 + 采样惩罚），
        // 记忆层不再清洗文本——循环墙的处置交给 pi 同款结构信号，不靠内容检测兜底
        Fixture f = fixture("摘要", List.of(), null, 1_000_000);
        String dirty = "分析完成，确认节点连接与采样参数正确。";
        f.memory().add(AiMessage.from(dirty));

        List<ChatMessage> msgs = f.memory().messages();
        AiMessage ai = (AiMessage) msgs.get(msgs.size() - 1);
        assertEquals(dirty, ai.text(), "记忆层不再改写文本内容");
    }

    // ===== per-model 压缩覆盖（agent.memory.compaction-overrides，pi 的 getCompactionSettings 口径）=====

    /** 带窗口档案 + 覆盖供给的手工装配：threshold 传 1（有窗口时被窗口推导覆盖，无影响）。 */
    private static Fixture overrideFixture(String summary, List<ChatMessage> seed, MemoryCheckpointStore store,
                                           java.util.function.Supplier<top.dddpeter.himate.memory.CompactionOverrides> supplier) {
        var profile = new top.dddpeter.himate.model.ModelProfile();
        profile.setStreaming(false);
        profile.setContextWindow(10_000L);
        FakeSummaryModel model = new FakeSummaryModel(summary);
        FakeStreamingModel streaming = new FakeStreamingModel(summary);
        UnaryOperator<AutoCompactingChatMemory.ModelProfileRef> refSupplier =
                ref -> new AutoCompactingChatMemory.ModelProfileRef(profile, p -> model, p -> streaming);
        List<AutoCompactingChatMemory.CompactionEvent> events = new ArrayList<>();
        AutoCompactingChatMemory m = new AutoCompactingChatMemory("test-session", refSupplier, 1,
                0, store, events::add);
        m.bindStore(new InMemoryStore(seed));
        m.setCompactionOverridesSupplier(supplier);
        return new Fixture(m, model, streaming, events);
    }

    @Test
    void 覆盖阈值低于窗口推导时提前触发压缩() {
        // window=10K → 推导阈值 6K、增长门 3K；seed 12 对 ≈2.8 千 tok：无覆盖时增量 < 门、
        // 总量 < 阈值不压缩。覆盖 compactThresholdTokens=2000 → 总量越线压缩；
        // keepRecentTokens=1000 保证折叠区间（≈1.8 千 tok）超过摘要区下限 500
        List<ChatMessage> seed = toolRounds(12, 300, 500);
        MemoryCheckpointStore store = newStore(newDb(true));
        top.dddpeter.himate.memory.CompactionOverrides overrides =
                new top.dddpeter.himate.memory.CompactionOverrides(2_000d, null, 1_000, null);
        Fixture f = overrideFixture("摘要", seed, store, () -> overrides);
        f.memory().add(UserMessage.from("继续"));

        assertTrue(phases(f).contains("compacted"),
                "覆盖阈值 2000 < 估算 2.8 千应触发压缩: " + phases(f));
    }

    @Test
    void 无覆盖时窗口推导阈值不触发压缩() {
        // 同 seed（≈2.8 千 tok）：无覆盖时阈值 6K、增长门 3K、保留区 12K 全吞 → 全不触发
        List<ChatMessage> seed = toolRounds(12, 300, 500);
        Fixture f = overrideFixture("摘要", seed, newStore(newDb(true)), () -> null);
        f.memory().add(UserMessage.from("继续"));

        assertTrue(phases(f).isEmpty(), "保留区预算吞掉全部原文时不应压缩: " + phases(f));
    }

    @Test
    void 覆盖保留区预算收紧后原文进入检查点() {
        // threshold=2000 触发压缩 + keepRecentTokens=1000 收紧保留区：折叠区间
        // （≈1.8 千 tok ≈ 9 条消息）归档为检查点
        List<ChatMessage> seed = toolRounds(12, 300, 500);
        MemoryCheckpointStore store = newStore(newDb(true));
        top.dddpeter.himate.memory.CompactionOverrides overrides =
                new top.dddpeter.himate.memory.CompactionOverrides(2_000d, null, 1_000, 1_000d);
        Fixture f = overrideFixture("摘要", seed, store, () -> overrides);
        f.memory().add(UserMessage.from("继续"));

        assertTrue(phases(f).contains("compacted"), "收紧保留区应触发折叠: " + phases(f));
        assertTrue(store.list("test-session").stream()
                        .anyMatch(c -> c.messageCount() >= 8),
                "被折叠的工具原文应归档为检查点");
    }

    @Test
    void 覆盖降级线提前触发占位降级() {
        // ceiling=3000 触发降级，threshold=4000 是降级目标（est 4.6 千 ≥ 3000 → 降 2-3 条
        // 到 4 千以下）；foldGate=20000 拉高增长门，降级后增量不再触发摘要压缩 → 只有 degraded
        List<ChatMessage> seed = toolRounds(20, 300, 500);
        top.dddpeter.himate.memory.CompactionOverrides overrides =
                new top.dddpeter.himate.memory.CompactionOverrides(4_000d, 3_000d, null, 20_000d);
        Fixture f = overrideFixture("摘要", seed, newStore(newDb(true)), () -> overrides);
        f.memory().add(UserMessage.from("继续"));

        List<String> phases = phases(f);
        assertTrue(phases.contains("degraded"), "覆盖降级线 3000 应触发占位降级: " + phases);
        assertFalse(phases.contains("compacted"), "降级已压到阈值下不应再触发摘要压缩: " + phases);
    }

    @Test
    void 坏覆盖供给按无覆盖处理不崩() {
        // supplier 抛异常（模拟 app_config 读取/解析失败）：压缩链路照常工作，行为同无覆盖
        List<ChatMessage> seed = toolRounds(12, 300, 500);
        Fixture f = overrideFixture("摘要", seed, newStore(newDb(true)), () -> {
            throw new IllegalStateException("bad config");
        });
        f.memory().add(UserMessage.from("继续"));

        assertTrue(phases(f).isEmpty(), "异常按无覆盖处理，不应触发压缩: " + phases(f));
    }

    @Test
    void 覆盖解析各形态() {
        var p = top.dddpeter.himate.memory.CompactionOverrides.class;
        // null/空白 → null
        assertNull(top.dddpeter.himate.memory.CompactionOverrides.parse(null));
        assertNull(top.dddpeter.himate.memory.CompactionOverrides.parse("  "));
        // 空对象 → null（无覆盖语义）
        assertNull(top.dddpeter.himate.memory.CompactionOverrides.parse("{}"));
        // 正常解析
        var o = top.dddpeter.himate.memory.CompactionOverrides.parse(
                "{\"compactThresholdTokens\":60000,\"keepRecentTokens\":9000}");
        assertEquals(60_000d, o.compactThresholdTokens());
        assertEquals(9_000, o.keepRecentTokens());
        assertNull(o.degradeCeilingTokens());
        // 非法 JSON → IllegalArgumentException（registry 侧 catch 后按无覆盖处理）
        assertThrows(IllegalArgumentException.class,
                () -> top.dddpeter.himate.memory.CompactionOverrides.parse("not-json"));
    }
}
