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
        final List<String> prompts = new ArrayList<>();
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
        final List<String> prompts = new ArrayList<>();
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

    @Test
    void compactsOldMessagesIntoSummaryAndKeepsRecent() {
        List<ChatMessage> seed = bigHistory(6); // system + 12 条
        Fixture f = fixture("这是摘要。", seed, newStore(newDb(true)), 1);

        f.memory().add(UserMessage.from("新问题"));

        List<ChatMessage> msgs = f.memory().messages();
        assertInstanceOf(SystemMessage.class, msgs.get(0), "system 保持在首位");
        assertInstanceOf(AiMessage.class, msgs.get(1), "摘要 AiMessage 紧随 system");
        assertTrue(((AiMessage) msgs.get(1)).text().contains("【历史对话摘要】"));
        assertTrue(((AiMessage) msgs.get(1)).text().contains("这是摘要。"));
        // system + 摘要 + 最近 KEEP_RECENT 条
        assertEquals(2 + AutoCompactingChatMemory.KEEP_RECENT, msgs.size());
        // 最近原文保留（最后一条是刚 add 的）
        assertInstanceOf(UserMessage.class, msgs.get(msgs.size() - 1));
        assertTrue(((UserMessage) msgs.get(msgs.size() - 1)).singleText().contains("新问题"));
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
        Fixture f = fixture("摘要", seed, store, 24_000); // 默认阈值
        f.memory().add(UserMessage.from("继续"));

        assertEquals(List.of("compacting", "compacted"), phases(f), "默认阈值下一次 add 即压缩");
        // 保留区从最后一对完整工具序列开始：调用36 + 结果36..39 + 调用37..39 + 新消息 = 9 条
        assertEquals(2 + 9, f.memory().messages().size());
        // 其余 36 对整体归档
        assertEquals(72, store.list("test-session").get(0).messageCount());
    }

    @Test
    void compactionFinishesBeforeAddReturnsAndNotifiesProgress() {
        List<ChatMessage> seed = bigHistory(6);
        Fixture f = fixture("摘要", seed, newStore(newDb(true)), 1);

        f.memory().add(UserMessage.from("新问题"));

        // add 返回时窗口已是压缩后的状态（同步：下一次模型请求拿到的就是小窗口）
        assertEquals(2 + AutoCompactingChatMemory.KEEP_RECENT, f.memory().messages().size());
        assertEquals(List.of("compacting", "compacted"), phases(f));
        AutoCompactingChatMemory.CompactionEvent done = f.events().get(1);
        assertEquals(seed.size() + 1, done.messageCount());
        assertEquals(f.memory().messages().size(), done.keptCount());
        assertEquals(1, done.checkpointSeq());
        assertTrue(done.estTokens() > done.estTokensAfter(), "压缩后估算 token 应显著下降");
    }

    @Test
    void compactedMessagesAreArchivedVerbatimAsCheckpoint() {
        List<ChatMessage> seed = bigHistory(6); // system + 12 条
        Db db = newDb(true);
        MemoryCheckpointStore store = newStore(db);
        Fixture f = fixture("这是摘要。", seed, store, 1);
        f.memory().add(UserMessage.from("新问题"));

        // 14 条保留最近 8 条：system 之后的前 5 条被移出窗口
        List<ChatMessage> expected = new ArrayList<>(seed.subList(1, 6));
        List<MemoryCheckpointStore.Checkpoint> list = store.list("test-session");
        assertEquals(1, list.size());
        assertEquals(MemoryCheckpointStore.KIND_COMPACT, list.get(0).kind());
        assertEquals(expected.size(), list.get(0).messageCount());
        assertEquals("这是摘要。", list.get(0).summary());
        // 原文可原样还原（反序列化后逐条相等、顺序不变）
        assertEquals(expected, store.messagesOf("test-session", 1));

        String summaryText = ((AiMessage) f.memory().messages().get(1)).text();
        assertTrue(summaryText.contains("检查点 #1"), "摘要应指向检查点供回溯: " + summaryText);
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
        Fixture f = fixture(null, seed, store, 1); // 摘要失败：只留下硬裁剪这一个检查点
        f.memory().add(UserMessage.from("latest"));

        // 222 条裁到 200：最旧的 22 条进检查点（无摘要），而不是静默丢弃
        List<MemoryCheckpointStore.Checkpoint> list = store.list("test-session");
        assertEquals(1, list.size());
        assertEquals(MemoryCheckpointStore.KIND_HARD_TRIM, list.get(0).kind());
        assertEquals(22, list.get(0).messageCount());
        assertNull(list.get(0).summary());
        assertEquals("m0", ((UserMessage) store.messagesOf("test-session", 1).get(0)).singleText());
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
        // 旧区间 21 条 × 7000 字符 ≈ 14.7 万字符 > 单块预算 6 万 → 3 块，最旧的消息也要进摘要
        List<ChatMessage> seed = bigSingleMessages(28);
        Fixture f = fixture("摘要", seed, newStore(newDb(true)), 1);
        f.memory().add(UserMessage.from("触发"));

        assertEquals(3, f.model().prompts.size());
        assertTrue(f.model().prompts.get(0).contains("MSG-0 "), "最旧的消息不能被静默丢弃");
        assertTrue(f.model().prompts.get(2).contains("MSG-20 "));
        String summaryText = ((AiMessage) f.memory().messages().get(1)).text();
        assertTrue(summaryText.contains("〔第 3 段〕"), "多块摘要按段拼接: " + summaryText);
        // 整个旧区间仍完整归档
        assertEquals(21, newStore(newDb(true)).list("test-session").get(0).messageCount());
    }

    @Test
    void tooManyChunksKeepsFirstAndRecentChunks() {
        // 旧区间 60 条 → 8 块，超过上限 4 块：首块（含上一轮摘要）+ 最近 3 块进摘要，其余只归档
        List<ChatMessage> seed = bigSingleMessages(67);
        Fixture f = fixture("摘要", seed, newStore(newDb(true)), 1);
        f.memory().add(UserMessage.from("触发"));

        assertEquals(AutoCompactingChatMemory.MAX_SUMMARY_CHUNKS, f.model().prompts.size());
        assertTrue(f.model().prompts.get(0).contains("MSG-0 "));
        assertTrue(f.model().prompts.get(1).contains("MSG-40 "));
        String summaryText = ((AiMessage) f.memory().messages().get(1)).text();
        assertTrue(summaryText.contains("另有 4 段较早的对话未纳入摘要"), summaryText);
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
        List<ChatMessage> seed = bigHistory(6); // ≈1.2 万 token
        var profile = new top.dddpeter.himate.model.ModelProfile();
        profile.setContextWindow(100_000L); // 有效阈值 = 6 万，兜底阈值 1 不应被用到
        Fixture f = fixture(profile, "摘要", seed, newStore(newDb(true)), 1);

        f.memory().add(UserMessage.from("新问题"));

        assertEquals(0, f.streaming().prompts.size(), "窗口 < contextWindow×0.6 不应触发压缩");
        assertEquals(seed.size() + 1, f.memory().messages().size(), "窗口不动");
        assertTrue(phases(f).isEmpty());
    }

    @Test
    void 小窗口按contextWindow比例触发压缩_兜底阈值不遮蔽() {
        List<ChatMessage> seed = bigHistory(6); // ≈1.2 万 token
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
        // 10 对 1000 字符消息（每条 ≈258 tok）：首次压缩后，摘要区只滑入 ~258 tok（<500 增量线）
        // → 即使成功冷却已过期，也不为几条小消息重打摘要
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        String body = "字".repeat(1000);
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
}
