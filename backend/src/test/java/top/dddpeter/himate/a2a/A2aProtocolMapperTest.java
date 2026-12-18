package top.dddpeter.himate.a2a;

import org.junit.jupiter.api.Test;
import top.dddpeter.himate.model.ChatRequest;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A2A 协议转译单测（PLAN-A2A-V1 #1 #6）：v1.0 出向格式、v0.3 入向兼容、错误码、Part 判别。
 */
class A2aProtocolMapperTest {

    private Map<String, Object> params(String role, Object... parts) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", role);
        msg.put("parts", List.of(parts));
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("message", msg);
        return p;
    }

    private Map<String, Object> textPart(String text) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("text", text);
        return m;
    }

    @Test
    void v1入向_无kind的textPart被识别() {
        ChatRequest req = A2aProtocolMapper.toChatRequest(params("ROLE_USER", textPart("你好")));
        assertEquals("你好", req.getMessage());
    }

    @Test
    void v03入向_带kind的textPart兼容() {
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("kind", "text");
        part.put("text", "老客户端");
        ChatRequest req = A2aProtocolMapper.toChatRequest(params("user", part));
        assertEquals("老客户端", req.getMessage());
    }

    @Test
    void contextId可放Message内或params顶层() {
        Map<String, Object> p = params("ROLE_USER", textPart("x"));
        @SuppressWarnings("unchecked")
        Map<String, Object> msg = (Map<String, Object>) p.get("message");
        msg.put("contextId", "ctx-1");
        assertEquals("ctx-1", A2aProtocolMapper.toChatRequest(p).getSessionId());

        Map<String, Object> p2 = params("ROLE_USER", textPart("x"));
        p2.put("contextId", "ctx-2");
        assertEquals("ctx-2", A2aProtocolMapper.toChatRequest(p2).getSessionId());
    }

    @Test
    void 非文本part被拒_非法参数() {
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("kind", "file");
        file.put("file", Map.of("name", "a.txt"));
        assertThrows(IllegalArgumentException.class,
                () -> A2aProtocolMapper.toChatRequest(params("ROLE_USER", file)));
    }

    @Test
    void agent角色与空文本被拒() {
        assertThrows(IllegalArgumentException.class,
                () -> A2aProtocolMapper.toChatRequest(params("ROLE_AGENT", textPart("hi"))));
        assertThrows(IllegalArgumentException.class,
                () -> A2aProtocolMapper.toChatRequest(params("ROLE_USER", textPart("   "))));
    }

    @Test
    void v1出向_task含status与artifacts() {
        Map<String, Object> task = A2aProtocolMapper.task("t1", "ctx-1",
                JsonRpc.States.COMPLETED, "完成", null);
        assertEquals("t1", task.get("id"));
        assertEquals("ctx-1", task.get("contextId"));
        @SuppressWarnings("unchecked")
        Map<String, Object> status = (Map<String, Object>) task.get("status");
        assertEquals(JsonRpc.States.COMPLETED, status.get("state"));
        assertNotNull(status.get("timestamp"));
        assertTrue(String.valueOf(status.get("timestamp")).endsWith("Z"), "ISO-8601 UTC");
        assertNotNull(task.get("artifacts"));
    }

    @Test
    void send响应为oneof包装() {
        Map<String, Object> task = A2aProtocolMapper.task("t1", "c", JsonRpc.States.WORKING, null, null);
        Map<String, Object> resp = A2aProtocolMapper.sendMessageResponse(task);
        assertTrue(resp.containsKey("task"));
        assertFalse(resp.containsKey("message"));
    }

    @Test
    void 流事件为statusUpdate与artifactUpdate() {
        Map<String, Object> su = A2aProtocolMapper.statusUpdate("t1", "c", JsonRpc.States.WORKING, false);
        assertTrue(su.containsKey("statusUpdate"));
        Map<String, Object> au = A2aProtocolMapper.artifactUpdate("t1", "c", "片段", true);
        assertTrue(au.containsKey("artifactUpdate"));
        Map<String, Object> ir = A2aProtocolMapper.inputRequired("t1", "c", "cf-1", "确认一下");
        assertTrue(ir.containsKey("statusUpdate"));
    }

    @Test
    void 错误码符合A2Aspec保留段() {
        assertEquals(-32001, JsonRpc.Codes.TASK_NOT_FOUND);
        assertEquals(-32002, JsonRpc.Codes.TASK_NOT_CANCELABLE);
        assertEquals(-32601, JsonRpc.Codes.METHOD_NOT_FOUND);
        assertEquals(-32051, JsonRpc.Codes.RATE_LIMITED);
    }

    @Test
    void 状态字典为SCREAMING_SNAKE_CASE() {
        assertEquals("TASK_STATE_COMPLETED", JsonRpc.States.COMPLETED);
        assertEquals("TASK_STATE_INPUT_REQUIRED", JsonRpc.States.INPUT_REQUIRED);
        assertEquals("ROLE_USER", JsonRpc.Roles.USER);
        assertTrue(JsonRpc.States.TERMINAL.contains(JsonRpc.States.CANCELED));
        assertFalse(JsonRpc.States.TERMINAL.contains(JsonRpc.States.WORKING));
    }
}
