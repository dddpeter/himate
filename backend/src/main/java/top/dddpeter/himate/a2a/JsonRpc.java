package top.dddpeter.himate.a2a;

import java.util.List;
import java.util.Map;

/**
 * A2A 协议 DTO（PLAN-A2A）：只在本包内流转，不外泄到 service 层。
 *
 * <p>字段命名与 A2A 0.3.0 JSON 一致（camelCase），序列化交给 fastjson2。
 *
 * @param jsonrpc    固定 "2.0"
 * @param id         请求 id（原样回显）
 * @param method     message/send | message/stream | tasks/get | tasks/cancel
 * @param params     方法参数（结构按方法不同）
 * @param result     成功结果（与 error 互斥）
 * @param error      错误对象（与 result 互斥）
 */
public record JsonRpc(String jsonrpc, Object id, String method, Map<String, Object> params,
                      Object result, JsonRpcError error) {

    /** JSON-RPC 错误对象。 */
    public record JsonRpcError(int code, String message) {
    }

    /** 成功响应。 */
    public static JsonRpc ok(Object id, Object result) {
        return new JsonRpc("2.0", id, null, null, result, null);
    }

    /** 错误响应。 */
    public static JsonRpc fail(Object id, int code, String message) {
        return new JsonRpc("2.0", id, null, null, null, new JsonRpcError(code, message));
    }

    /** 协议常量：错误码与状态字典。 */
    public static final class Codes {
        public static final int PARSE_ERROR = -32700;
        public static final int INVALID_REQUEST = -32600;
        public static final int METHOD_NOT_FOUND = -32601;
        public static final int INVALID_PARAMS = -32602;
        public static final int INTERNAL = -32603;

        private Codes() {
        }
    }

    /** Task 状态字典（A2A 0.3.0）。 */
    public static final class States {
        public static final String SUBMITTED = "submitted";
        public static final String WORKING = "working";
        public static final String COMPLETED = "completed";
        public static final String FAILED = "failed";
        public static final String CANCELED = "canceled";
        public static final String INPUT_REQUIRED = "input-required";

        private States() {
        }
    }

    /** 从 params.message 取纯文本（拼接所有 text part）；无文本返回 null。 */
    public static String textOf(Map<String, Object> params) {
        if (params == null || !(params.get("message") instanceof Map<?, ?> msg)) {
            return null;
        }
        if (!(msg.get("parts") instanceof List<?> parts)) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (Object o : parts) {
            if (o instanceof Map<?, ?> p && "text".equals(p.get("kind")) && p.get("text") != null) {
                sb.append(p.get("text"));
            }
        }
        return sb.isEmpty() ? null : sb.toString();
    }
}
