package top.dddpeter.himate.a2a;

import org.junit.jupiter.api.Test;

import top.dddpeter.himate.model.ChatRequest;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A2A 协议转译单测（PLAN-A2A）：入向 Message→ChatRequest、出向 Task/事件结构、错误入参拒绝。
 */
class A2aProtocolMapperTest {

    private Map<String, Object> message(String text, String contextId) {
        Map<String, Object> msg = new java.util.LinkedHashMap<>();
        msg.put("kind", "message");
        msg.put("role", "user");
        msg.put("parts", List.of(Map.of("kind", "text", "text", text)));
        if (contextId != null) {
            msg.put("contextId", contextId);
        }
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        params.put("message", msg);
        return params;
    }

    @Test
    void 文本消息转ChatRequest() {
        ChatRequest req = A2aProtocolMapper.toChatRequest(message("你好", "ctx-1"));
        assertEquals("你好", req.getMessage());
        assertEquals("ctx-1", req.getSessionId());
    }

    @Test
    void 无contextId时sessionId留空() {
        ChatRequest req = A2aProtocolMapper.toChatRequest(message("你好", null));
        assertEquals("你好", req.getMessage());
        assertNull(req.getSessionId());
    }

    @Test
    void metadata透传模型与模式() {
        Map<String, Object> params = message("hi", "c1");
        Map<String, Object> meta = Map.of("modelId", "m-1", "chatMode", "research", "skills", List.of("a", "b"));
        ((Map<?, ?>) params.get("message")).getClass();
        @SuppressWarnings("unchecked")
        Map<String, Object> msg = (Map<String, Object>) params.get("message");
        msg.put("metadata", meta);

        ChatRequest req = A2aProtocolMapper.toChatRequest(params);
        assertEquals("m-1", req.getModelId());
        assertEquals("research", req.getChatMode());
        assertEquals(List.of("a", "b"), req.getSkills());
    }

    @Test
    void 缺message或空文本被拒() {
        assertThrows(IllegalArgumentException.class, () -> A2aProtocolMapper.toChatRequest(null));
        assertThrows(IllegalArgumentException.class, () -> A2aProtocolMapper.toChatRequest(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> A2aProtocolMapper.toChatRequest(message("   ", "c1")));
    }

    @Test
    void 非user角色被拒() {
        Map<String, Object> params = message("hi", "c1");
        @SuppressWarnings("unchecked")
        Map<String, Object> msg = (Map<String, Object>) params.get("message");
        msg.put("role", "agent");
        assertThrows(IllegalArgumentException.class, () -> A2aProtocolMapper.toChatRequest(params));
    }

    @Test
    void 文件part被拒() {
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        Map<String, Object> msg = new java.util.LinkedHashMap<>();
        msg.put("role", "user");
        msg.put("parts", List.of(Map.of("kind", "file", "file", Map.of("name", "a.pdf"))));
        params.put("message", msg);
        assertThrows(IllegalArgumentException.class, () -> A2aProtocolMapper.toChatRequest(params));
    }

    @Test
    void task结构含状态与正文() {
        Map<String, Object> task = A2aProtocolMapper.task("t1", "c1", JsonRpc.States.COMPLETED, "答案", null);
        assertEquals("task", task.get("kind"));
        assertEquals("t1", task.get("id"));
        assertEquals("c1", task.get("contextId"));
        @SuppressWarnings("unchecked")
        Map<String, Object> status = (Map<String, Object>) task.get("status");
        assertEquals(JsonRpc.States.COMPLETED, status.get("state"));
        assertTrue(task.containsKey("artifacts"), "正文进 artifacts");
    }

    @Test
    void task错误文案进状态消息() {
        Map<String, Object> task = A2aProtocolMapper.task("t1", "c1", JsonRpc.States.FAILED, null, "炸了");
        @SuppressWarnings("unchecked")
        Map<String, Object> status = (Map<String, Object>) task.get("status");
        assertEquals(JsonRpc.States.FAILED, status.get("state"));
        assertTrue(status.containsKey("message"), "错误文案进 status.message");
    }

    @Test
    void inputRequired事件携带confirmId() {
        Map<String, Object> ev = A2aProtocolMapper.inputRequired("t1", "c1", "sh-9", "要删文件");
        assertEquals("status-update", ev.get("kind"));
        @SuppressWarnings("unchecked")
        Map<String, Object> status = (Map<String, Object>) ev.get("status");
        assertEquals(JsonRpc.States.INPUT_REQUIRED, status.get("state"));
        @SuppressWarnings("unchecked")
        Map<String, Object> msg = (Map<String, Object>) status.get("message");
        @SuppressWarnings("unchecked")
        Map<String, Object> metadata = (Map<String, Object>) msg.get("metadata");
        assertEquals("sh-9", metadata.get("confirmId"));
    }

    @Test
    void artifactUpdate首块append为false后续为true() {
        assertEquals(Boolean.FALSE, A2aProtocolMapper.artifactUpdate("t1", "c1", "a", false).get("append"));
        assertEquals(Boolean.TRUE, A2aProtocolMapper.artifactUpdate("t1", "c1", "b", true).get("append"));
    }

    @Test
    void textOf拼接文本part() {
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        Map<String, Object> msg = new java.util.LinkedHashMap<>();
        msg.put("parts", List.of(Map.of("kind", "text", "text", "甲"), Map.of("kind", "text", "text", "乙")));
        params.put("message", msg);
        assertEquals("甲乙", JsonRpc.textOf(params));
        assertNull(JsonRpc.textOf(null));
    }
}
