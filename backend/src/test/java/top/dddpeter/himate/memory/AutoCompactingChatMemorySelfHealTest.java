package top.dddpeter.himate.memory;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import org.junit.jupiter.api.Test;
import top.dddpeter.himate.llm.MessageSanitizer;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AutoCompactingChatMemory 自愈行为测试：add 时缺 id 就地归一化（使按 id 的压缩配对恢复
 * 生效）、sanitize() 修复残留畸形序列并落盘、bindStore 恢复历史时顺带修复存量脏数据。
 */
class AutoCompactingChatMemorySelfHealTest {

    /** 捕获型 fake store：记录每次 updateMessages 写入。 */
    static class CapturingStore implements ChatMemoryStore {
        List<ChatMessage> persisted = new ArrayList<>();

        @Override
        public List<ChatMessage> getMessages(Object memoryId) {
            return new ArrayList<>(persisted);
        }

        @Override
        public void updateMessages(Object memoryId, List<ChatMessage> messages) {
            persisted = new ArrayList<>(messages);
        }

        @Override
        public void deleteMessages(Object memoryId) {
            persisted.clear();
        }
    }

    private static AutoCompactingChatMemory newMemory() {
        return new AutoCompactingChatMemory("sess-test", ref -> null,
                Double.MAX_VALUE /* 永不触发压缩 */, null, null);
    }

    private static ToolExecutionRequest req(String id) {
        return ToolExecutionRequest.builder().id(id).name("weather").arguments("{}").build();
    }

    @Test
    void addFillsNullIdOnAiMessageRequests() {
        AutoCompactingChatMemory memory = newMemory();
        memory.add(AiMessage.builder().text("").toolExecutionRequests(List.of(req(null))).build());

        AiMessage stored = (AiMessage) memory.messages().get(0);
        assertNotNull(stored.toolExecutionRequests().get(0).id(), "入库即应补合成 id");
        assertTrue(stored.toolExecutionRequests().get(0).id().startsWith("call_mem_"));
    }

    @Test
    void addClaimsUnfulfilledRequestIdForNullIdResult() {
        AutoCompactingChatMemory memory = newMemory();
        memory.add(UserMessage.from("查天气"));
        memory.add(AiMessage.builder().text("").toolExecutionRequests(List.of(req("call_1"), req(null))).build());
        memory.add(ToolExecutionResultMessage.from("call_1", "weather", "晴"));
        memory.add(ToolExecutionResultMessage.from(null, "weather", "雨"));

        ToolExecutionResultMessage last = (ToolExecutionResultMessage) memory.messages().get(3);
        assertEquals("call_mem_1", last.id(), "缺 id 结果应按序认领未消费的请求 id");
    }

    @Test
    void sanitizeRepairsStoredDirtySequenceAndPersists() {
        AutoCompactingChatMemory memory = newMemory();
        CapturingStore store = new CapturingStore();
        memory.bindStore(store);
        // 模拟工具链中途失败残留：tool_calls 无回应 + 后续 user 消息（每轮都会被网关拒绝）
        memory.add(UserMessage.from("查天气"));
        memory.add(AiMessage.builder().text("").toolExecutionRequests(List.of(req("call_1"))).build());
        memory.add(UserMessage.from("换个城市"));

        assertTrue(memory.sanitize(), "畸形序列应触发修复写回");
        List<ChatMessage> repaired = memory.messages();
        assertEquals(4, repaired.size());
        ToolExecutionResultMessage synthesized = (ToolExecutionResultMessage) repaired.get(2);
        assertEquals("call_1", synthesized.id());
        assertEquals(MessageSanitizer.INTERRUPTED_RESULT_TEXT, synthesized.text());
        assertEquals(repaired, store.persisted, "修复结果应落盘");
        assertFalse(memory.sanitize(), "修复后再次 sanitize 应为零成本无操作");
    }

    @Test
    void bindStoreRepairsLegacyDirtyHistory() {
        // 存量脏会话：恢复历史时（bindStore）顺带修复
        CapturingStore store = new CapturingStore();
        store.persisted = new ArrayList<>(List.of(
                SystemMessage.from("s"),
                UserMessage.from("查天气"),
                AiMessage.builder().text("").toolExecutionRequests(List.of(
                        ToolExecutionRequest.builder().id(null).name("weather").arguments("{}").build())).build(),
                ToolExecutionResultMessage.from(null, "weather", "晴"),
                UserMessage.from("谢谢")));

        AutoCompactingChatMemory memory = newMemory();
        memory.bindStore(store);

        AiMessage ai = (AiMessage) memory.messages().get(2);
        String requestId = ai.toolExecutionRequests().get(0).id();
        assertNotNull(requestId);
        assertEquals(requestId, ((ToolExecutionResultMessage) memory.messages().get(3)).id(),
                "恢复历史后缺 id 配对应已补齐");
        assertEquals(memory.messages(), store.persisted, "修复结果应落盘");
    }
}
