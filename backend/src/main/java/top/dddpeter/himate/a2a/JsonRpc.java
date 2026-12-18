package top.dddpeter.himate.a2a;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A2A 协议 DTO（PLAN-A2A）：只在本包内流转，不外泄到 service 层。
 *
 * <p>字段命名与 A2A JSON 一致（camelCase），序列化交给 fastjson2。
 * PLAN-A2A-V1 #1/#6：状态/角色字典升 v1.0（SCREAMING_SNAKE_CASE），错误码补 A2A spec 保留段。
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
        /** A2A spec 保留：TaskNotFound（含归属不符——不泄露 taskId 存在性）。 */
        public static final int TASK_NOT_FOUND = -32001;
        /** A2A spec 保留：TaskNotCancelable（已终态）。 */
        public static final int TASK_NOT_CANCELABLE = -32002;
        /** 自定义段 -32050..-32059：Unauthorized（peer token 无效/吊销）。 */
        public static final int UNAUTHORIZED = -32050;
        /** Rate limited。 */
        public static final int RATE_LIMITED = -32051;
        /** Untrusted peer（预留）。 */
        public static final int UNTRUSTED_PEER = -32052;

        private Codes() {
        }
    }

    /** Task 状态字典（A2A v1.0）。 */
    public static final class States {
        public static final String SUBMITTED = "TASK_STATE_SUBMITTED";
        public static final String WORKING = "TASK_STATE_WORKING";
        public static final String COMPLETED = "TASK_STATE_COMPLETED";
        public static final String FAILED = "TASK_STATE_FAILED";
        public static final String CANCELED = "TASK_STATE_CANCELED";
        public static final String INPUT_REQUIRED = "TASK_STATE_INPUT_REQUIRED";
        public static final String REJECTED = "TASK_STATE_REJECTED";

        /** 终态集合（看门狗/幂等更新判定用）。 */
        public static final Set<String> TERMINAL = Set.of(COMPLETED, FAILED, CANCELED, REJECTED);

        private States() {
        }
    }

    /** 消息角色（A2A v1.0）。 */
    public static final class Roles {
        public static final String USER = "ROLE_USER";
        public static final String AGENT = "ROLE_AGENT";

        private Roles() {
        }
    }

    /** 从 params.message 取纯文本（拼接所有 text part）；v1.0（无 kind）与 v0.3（kind:text）都认。 */
    public static String textOf(Map<String, Object> params) {
        if (params == null || !(params.get("message") instanceof Map<?, ?> msg)) {
            return null;
        }
        if (!(msg.get("parts") instanceof List<?> parts)) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (Object o : parts) {
            if (o instanceof Map<?, ?> p && p.get("text") != null && isTextPart(p)) {
                sb.append(p.get("text"));
            }
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    /** text part 判别：v1.0 成员存在性（有 text 即 text）；v0.3 要求 kind=text。 */
    static boolean isTextPart(Map<?, ?> p) {
        Object kind = p.get("kind");
        return kind == null || "text".equals(kind);
    }
}
