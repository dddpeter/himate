package top.dddpeter.himate.a2a;

import com.alibaba.fastjson2.JSON;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import top.dddpeter.himate.service.HiMateService;
import top.dddpeter.himate.service.StreamCardObserver;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A2A 端点（PLAN-A2A / PLAN-A2A-V1）：
 * <ul>
 *   <li>{@code GET /.well-known/agent-card.json} — Agent Card（免鉴权，AuthFilter 白名单）</li>
 *   <li>{@code POST /a2a} — JSON-RPC 2.0：message/send、tasks/get、tasks/cancel（同步 JSON，v1.0 wire）</li>
 *   <li>{@code POST /a2a}（Accept: text/event-stream）— message/stream（SSE）</li>
 *   <li>{@code POST /api/v1/himate/a2a/tasks/{taskId}/confirm} — 确认卡放行回传（需 Bearer）</li>
 *   <li>{@code /api/v1/himate/a2a/peers} — peer 管理（需登录 JWT）：生成 token（明文只返回一次）/列表/吊销</li>
 *   <li>{@code /api/v1/himate/a2a/outbound-peers} — 出站对端管理（需登录 JWT）</li>
 * </ul>
 *
 * <p>总开关 {@code himate.a2a.enabled}（默认 true）：关闭时 /a2a 返回 404、Agent Card 不发布。
 *
 * <p>安全（PLAN-A2A-V1 批次 S）：peer token 与登录 JWT 解耦（AuthFilter 写 {@link A2aIdentity#ATTR}）；
 * 任务按归属键隔离（#10）；限流在进 DB 之前判（#11）；入站文本正则中和 + 边界声明（#7）。
 */
@RestController
public class A2aController {

    private static final Logger log = LoggerFactory.getLogger(A2aController.class);

    private final A2aAgentCardService agentCardService;
    private final A2aTaskRunner runner;
    private final A2aTaskStore taskStore;
    private final HiMateService hiMateService;
    private final A2aAuthenticator authenticator;
    private final A2aPeerStore peerStore;
    private final A2aRateLimiter rateLimiter;
    private final boolean enabled;
    private final boolean inboundFilterEnabled;

    public A2aController(A2aAgentCardService agentCardService, A2aTaskRunner runner, A2aTaskStore taskStore,
                         HiMateService hiMateService, A2aAuthenticator authenticator, A2aPeerStore peerStore,
                         A2aRateLimiter rateLimiter,
                         @Value("${himate.a2a.enabled:true}") boolean enabled,
                         @Value("${himate.a2a.inbound-filter.enabled:true}") boolean inboundFilterEnabled) {
        this.agentCardService = agentCardService;
        this.runner = runner;
        this.taskStore = taskStore;
        this.hiMateService = hiMateService;
        this.authenticator = authenticator;
        this.peerStore = peerStore;
        this.rateLimiter = rateLimiter;
        this.enabled = enabled;
        this.inboundFilterEnabled = inboundFilterEnabled;
    }

    /** Agent Card（免鉴权）。 */
    @GetMapping("/.well-known/agent-card.json")
    public ResponseEntity<Map<String, Object>> agentCard(HttpServletRequest request) {
        if (!enabled) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(agentCardService.card(request.getScheme(), request.getHeader("Host")));
    }

    /** A2A 只读状态（设置页面板用；需 Bearer）。 */
    @GetMapping("/api/v1/himate/a2a/status")
    public Map<String, Object> status(HttpServletRequest request) {
        Map<String, Object> card = agentCardService.card(request.getScheme(), request.getHeader("Host"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> ifaces = (List<Map<String, Object>>) card.get("supportedInterfaces");
        out.put("protocolVersion", ifaces.isEmpty() ? null : ifaces.get(0).get("protocolVersion"));
        out.put("url", card.get("url"));
        out.put("agentCardUrl", request.getScheme() + "://" + request.getHeader("Host")
                + "/.well-known/agent-card.json");
        Object skills = card.get("skills");
        out.put("skillCount", skills instanceof List<?> l ? l.size() : 0);
        out.put("taskCount", taskStore.countAll());
        return out;
    }

    /** JSON-RPC 同步端点（需 Bearer）：message/send、tasks/get、tasks/cancel。 */
    @PostMapping(value = "/a2a", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> handle(@RequestBody String body, HttpServletRequest request) {
        if (!enabled) {
            return ResponseEntity.notFound().build();
        }
        JsonRpc req;
        try {
            req = JSON.parseObject(body, JsonRpc.class);
        } catch (Exception e) {
            return rpc(JsonRpc.fail(null, JsonRpc.Codes.INVALID_REQUEST, "Invalid Request"));
        }
        if (req == null || req.method() == null) {
            return rpc(JsonRpc.fail(null, JsonRpc.Codes.INVALID_REQUEST, "Invalid Request"));
        }
        Object id = req.id();
        A2aIdentity identity = identityOf(request);
        // #11：限流在进 DB 之前判
        if (!rateLimiter.allow(identity)) {
            return ResponseEntity.status(429).contentType(jsonUtf8())
                    .header("Retry-After", "60")
                    .body(JSON.toJSONString(JsonRpc.fail(id, JsonRpc.Codes.RATE_LIMITED, "Rate limited")));
        }
        try {
            return switch (req.method()) {
                case "message/send", "SendMessage" -> rpc(JsonRpc.ok(id, sendMessage(req.params(), identity)));
                case "tasks/get" -> rpc(JsonRpc.ok(id, getTask(req.params(), identity)));
                case "tasks/cancel" -> rpc(JsonRpc.ok(id, cancelTask(req.params(), identity)));
                default -> rpc(JsonRpc.fail(id, JsonRpc.Codes.METHOD_NOT_FOUND, "Method not found"));
            };
        } catch (A2aException e) {
            return rpc(JsonRpc.fail(id, e.code(), e.getMessage()));
        } catch (IllegalArgumentException e) {
            return rpc(JsonRpc.fail(id, JsonRpc.Codes.INVALID_PARAMS, e.getMessage()));
        } catch (Exception e) {
            log.error("A2A 内部错误: method={}", req.method(), e);
            return rpc(JsonRpc.fail(id, JsonRpc.Codes.INTERNAL, "Internal error"));
        }
    }

    /** message/stream（SSE）：客户端带 Accept: text/event-stream 时由 Spring 协商到本方法。 */
    @PostMapping(value = "/a2a", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter handleStream(@RequestBody String body, HttpServletRequest request) {
        if (!enabled) {
            throw new IllegalStateException("A2A disabled");
        }
        JsonRpc req = JSON.parseObject(body, JsonRpc.class);
        if (req == null || !("message/stream".equals(req.method()) || "SendSubscribe".equals(req.method()))) {
            throw new IllegalArgumentException("method must be message/stream");
        }
        A2aIdentity identity = identityOf(request);
        A2aTaskRunner.ChatRequestHolder holder = holder(req.params(), identity);
        SseEmitter emitter = new SseEmitter(0L);
        StreamCardAccept accept = new StreamCardAccept(emitter, req.id());
        String taskId = runner.startStream(holder, accept, identity.ownerKey());
        accept.bind(taskId, holder.sessionId());
        return emitter;
    }

    /** 确认卡放行回传（需 Bearer）：body {confirmId, approve}；归属校验同 tasks/get。 */
    @PostMapping("/api/v1/himate/a2a/tasks/{taskId}/confirm")
    public Map<String, Object> confirm(@PathVariable String taskId, @RequestBody Map<String, Object> body,
                                       HttpServletRequest request) {
        if (!enabled) {
            return Map.of("ok", false, "error", "not_found");
        }
        String owner = identityOf(request).ownerKey();
        if (taskStore.findOwned(taskId, owner) == null) {
            return Map.of("ok", false, "error", "task_not_found");
        }
        String confirmId = body == null ? null : String.valueOf(body.get("confirmId"));
        boolean approve = body != null && Boolean.TRUE.equals(body.get("approve"));
        boolean ok = confirmId != null && runner.settleConfirm(confirmId, approve);
        return Map.of("ok", ok, "taskId", taskId);
    }

    // ==================== peer 管理（需登录 JWT；/api/ 前缀不走 peer token 通道） ====================

    /** 新建 peer：明文 token 只在此响应返回一次，库中只落 hash。 */
    @PostMapping("/api/v1/himate/a2a/peers")
    public Map<String, Object> createPeer(@RequestBody Map<String, Object> body) {
        String name = body == null ? null : String.valueOf(body.get("name"));
        if (name == null || name.isBlank() || !name.matches("[A-Za-z0-9_\\-]{1,64}")) {
            return Map.of("ok", false, "error", "name must match [A-Za-z0-9_-]{1,64}");
        }
        int rate = body.get("rateLimitPerMin") instanceof Number n ? n.intValue() : 60;
        try {
            String token = authenticator.createPeer(name, rate);
            return Map.of("ok", true, "name", name, "token", token);
        } catch (IllegalStateException e) {
            return Map.of("ok", false, "error", "peer already exists");
        }
    }

    /** peer 列表（不含 token/hash）。 */
    @GetMapping("/api/v1/himate/a2a/peers")
    public Map<String, Object> listPeers() {
        return Map.of("ok", true, "peers", peerStore.listPeers());
    }

    /** 吊销 peer（删行，token 立即失效）。 */
    @DeleteMapping("/api/v1/himate/a2a/peers/{name}")
    public Map<String, Object> deletePeer(@PathVariable String name) {
        return Map.of("ok", peerStore.deletePeer(name) > 0, "name", name);
    }

    // ==================== 出站对端管理（需登录 JWT） ====================

    @PostMapping("/api/v1/himate/a2a/outbound-peers")
    public Map<String, Object> upsertOutbound(@RequestBody Map<String, Object> body) {
        String name = body == null ? null : String.valueOf(body.get("name"));
        String url = body == null ? null : String.valueOf(body.get("url"));
        if (name == null || name.isBlank() || url == null || url.isBlank()) {
            return Map.of("ok", false, "error", "name and url are required");
        }
        peerStore.upsertOutbound(name, url, str(body.get("token")),
                str(body.get("tenant")), str(body.get("capabilities")));
        return Map.of("ok", true, "name", name);
    }

    @GetMapping("/api/v1/himate/a2a/outbound-peers")
    public Map<String, Object> listOutbound() {
        return Map.of("ok", true, "peers", peerStore.listOutbound());
    }

    @DeleteMapping("/api/v1/himate/a2a/outbound-peers/{name}")
    public Map<String, Object> deleteOutbound(@PathVariable String name) {
        return Map.of("ok", peerStore.deleteOutbound(name) > 0, "name", name);
    }

    // ==================== 内部 ====================

    /** 协议级异常：携带 A2A spec 错误码（-32001/-32002）。 */
    static final class A2aException extends RuntimeException {
        private final int code;

        A2aException(int code, String message) {
            super(message);
            this.code = code;
        }

        int code() {
            return code;
        }
    }

    /** 当前调用方身份：AuthFilter 已写入；缺省按 user（仅 /api/ 管理端点会走到）。 */
    static A2aIdentity identityOf(HttpServletRequest request) {
        Object attr = request.getAttribute(A2aIdentity.ATTR);
        return attr instanceof A2aIdentity i ? i : A2aIdentity.USER;
    }

    /** SSE 观察者：把 HiMate 事件转译为 A2A 事件并写出。 */
    private final class StreamCardAccept implements StreamCardObserver {
        private final SseEmitter emitter;
        private final Object id;
        private final StringBuilder buf = new StringBuilder();
        private String taskId;
        private String contextId;

        StreamCardAccept(SseEmitter emitter, Object id) {
            this.emitter = emitter;
            this.id = id;
        }

        void bind(String taskId, String contextId) {
            this.taskId = taskId;
            this.contextId = contextId;
        }

        @Override
        public void onToken(String token) {
            if (token != null) {
                boolean first = buf.isEmpty();
                buf.append(token);
                send(A2aProtocolMapper.artifactUpdate(taskId, contextId, token, !first));
            }
        }

        @Override
        public void onThinking(String text) {
        }

        @Override
        public void onBeforeTool() {
        }

        @Override
        public void onToolCall(String id, String name, String args, int round) {
            send(A2aProtocolMapper.statusUpdate(taskId, contextId, JsonRpc.States.WORKING, false));
        }

        @Override
        public void onToolResult(String id, String name, String output, Long durationMs) {
        }

        @Override
        public void onRound(int round) {
        }

        @Override
        public void onUsage(Map<String, Object> usage) {
        }

        @Override
        public void onConfirmRequired(String confirmId, String description, String kind) {
            send(A2aProtocolMapper.inputRequired(taskId, contextId, confirmId, description));
        }

        @Override
        public void onFinal(String fullText, String errorCode, String errorMessage) {
            String state = errorCode == null ? JsonRpc.States.COMPLETED : JsonRpc.States.FAILED;
            send(A2aProtocolMapper.statusUpdate(taskId, contextId, state, true));
            // v1.0：流结束用 SSE 注释标记（data:{} 会让 JSON-RPC 客户端解析失败）
            try {
                emitter.send(SseEmitter.event().comment("done"));
            } catch (Exception e) {
                log.debug("A2A SSE 结束标记发送失败: {}", e.getMessage());
            }
            emitter.complete();
        }

        private void send(Map<String, Object> event) {
            try {
                emitter.send(SseEmitter.event().data(JSON.toJSONString(JsonRpc.ok(id, event)),
                        new MediaType("application", "json", StandardCharsets.UTF_8)));
            } catch (Exception e) {
                log.debug("A2A SSE 发送失败（客户端可能已断开）: {}", e.getMessage());
            }
        }
    }

    /** 组装 JSON-RPC 响应（显式 UTF-8，防中文变 '?'）。 */
    private ResponseEntity<String> rpc(JsonRpc r) {
        return ResponseEntity.ok().contentType(jsonUtf8()).body(JSON.toJSONString(r));
    }

    private static MediaType jsonUtf8() {
        return new MediaType("application", "json", StandardCharsets.UTF_8);
    }

    /** message/send：同步等终态（v1.0 oneof 包装）。 */
    private Map<String, Object> sendMessage(Map<String, Object> params, A2aIdentity identity) {
        A2aTaskRunner.ChatRequestHolder holder = holder(params, identity);
        if (!rateLimiter.tryAcquireSendSlot()) {
            throw new A2aException(JsonRpc.Codes.RATE_LIMITED, "Too many concurrent send requests");
        }
        try {
            return A2aProtocolMapper.sendMessageResponse(runner.send(holder, identity.ownerKey()));
        } finally {
            rateLimiter.releaseSendSlot();
        }
    }

    /** tasks/get：归属内读取；不存在或归属不符一律 -32001（不泄露存在性）。 */
    private Map<String, Object> getTask(Map<String, Object> params, A2aIdentity identity) {
        String id = taskIdOf(params);
        Map<String, Object> row = taskStore.findOwned(id, identity.ownerKey());
        if (row == null) {
            throw new A2aException(JsonRpc.Codes.TASK_NOT_FOUND, "Task not found");
        }
        return toTask(row);
    }

    /** tasks/cancel：不存在/归属不符 -32001；已终态 -32002。 */
    private Map<String, Object> cancelTask(Map<String, Object> params, A2aIdentity identity) {
        String id = taskIdOf(params);
        Map<String, Object> row = runner.cancel(id, identity.ownerKey());
        if (row == null) {
            throw new A2aException(JsonRpc.Codes.TASK_NOT_FOUND, "Task not found");
        }
        if (JsonRpc.States.CANCELED.equals(String.valueOf(row.get("state")))) {
            return toTask(row);
        }
        if (JsonRpc.States.TERMINAL.contains(String.valueOf(row.get("state")))) {
            throw new A2aException(JsonRpc.Codes.TASK_NOT_CANCELABLE, "Task is already in a terminal state");
        }
        return toTask(row);
    }

    private static Map<String, Object> toTask(Map<String, Object> row) {
        return A2aProtocolMapper.task(String.valueOf(row.get("id")), String.valueOf(row.get("session_id")),
                String.valueOf(row.get("state")), (String) row.get("last_text"), (String) row.get("error"));
    }

    /** params.id 校验（缺失或字面 "null" 拒绝）。 */
    private String taskIdOf(Map<String, Object> params) {
        String id = params == null ? null : String.valueOf(params.get("id"));
        if (id == null || id.isBlank() || "null".equals(id)) {
            throw new IllegalArgumentException("params.id is required");
        }
        return id;
    }

    /** params → ChatRequestHolder：入站过滤（#7）+ sessionId 经 ensureSession 保证非空。 */
    private A2aTaskRunner.ChatRequestHolder holder(Map<String, Object> params, A2aIdentity identity) {
        top.dddpeter.himate.model.ChatRequest request = A2aProtocolMapper.toChatRequest(params);
        if (inboundFilterEnabled) {
            request.setMessage(A2aInboundFilter.apply(request.getMessage(), identity.toString()));
        }
        String sessionId = top.dddpeter.himate.service.HiMateService.ensureSession(request.getSessionId());
        request.setSessionId(sessionId);
        return new A2aTaskRunner.ChatRequestHolder(request, sessionId);
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
