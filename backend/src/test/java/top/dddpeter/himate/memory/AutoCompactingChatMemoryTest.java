package top.dddpeter.himate.memory;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AutoCompactingChatMemory 核心行为测试：压缩触发、摘要写回、工具序列边界、失败降级。
 * 摘要模型用 fake ChatModel，线程池同步执行（run 直接跑），不依赖真实模型。
 */
class AutoCompactingChatMemoryTest {

    /** 同步执行压缩任务的 fake executor。 */
    private static AutoCompactingChatMemory.CompactExecutor syncExecutor() {
        return Runnable::run;
    }

    private static AutoCompactingChatMemory newMemory(String summary, List<ChatMessage> seed) {
        ChatModel fakeModel = new ChatModel() {
            @Override
            public String chat(String prompt) {
                return summary;
            }
        };
        UnaryOperator<AutoCompactingChatMemory.ModelProfileRef> supplier =
                ref -> new AutoCompactingChatMemory.ModelProfileRef(
                        new top.dddpeter.himate.model.ModelProfile(), p -> fakeModel);
        AutoCompactingChatMemory m = new AutoCompactingChatMemory("test-session", supplier, 1, syncExecutor());
        m.bindStore(new InMemoryStore(seed));
        return m;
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

    @Test
    void compactsOldMessagesIntoSummaryAndKeepsRecent() {
        List<ChatMessage> seed = bigHistory(6); // system + 12 条
        AutoCompactingChatMemory m = newMemory("这是摘要。", seed);

        // 触发：add 一条新消息（同步压缩）
        m.add(UserMessage.from("新问题"));

        List<ChatMessage> msgs = m.messages();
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

        AutoCompactingChatMemory m = newMemory("摘要", seed);
        m.add(UserMessage.from("触发"));

        List<ChatMessage> msgs = m.messages();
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
        AutoCompactingChatMemory m = newMemory(null, seed); // 模型返回 null → 跳过压缩

        m.add(UserMessage.from("新问题"));

        assertEquals(seed.size() + 1, m.messages().size(), "摘要失败时窗口不裁剪");
    }

    @Test
    void smallWindowNeverCompacts() {
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        seed.add(UserMessage.from("hi"));
        seed.add(AiMessage.from("hello"));
        AutoCompactingChatMemory m = newMemory("摘要", seed);
        m.add(UserMessage.from("again"));
        // 条数 ≤ KEEP_RECENT+2，即使 token 估算超阈值也不压缩
        assertEquals(4, m.messages().size());
    }

    @Test
    void systemMessageIsReplacedNotAppended() {
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("旧 system"));
        seed.add(UserMessage.from("hi"));
        AutoCompactingChatMemory m = newMemory("摘要", seed);
        m.add(SystemMessage.from("新 system"));
        List<ChatMessage> msgs = m.messages();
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
        AutoCompactingChatMemory m = newMemory(null, seed); // 摘要失败走纯裁窗
        m.add(UserMessage.from("latest"));

        assertTrue(m.messages().size() <= AutoCompactingChatMemory.HARD_MAX_MESSAGES,
                "硬上限生效: " + m.messages().size());
        assertEquals("latest", ((UserMessage) m.messages().get(m.messages().size() - 1)).singleText());
    }
}
