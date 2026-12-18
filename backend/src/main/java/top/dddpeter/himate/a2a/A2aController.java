package top.dddpeter.himate.a2a;

import com.alibaba.fastjson2.JSON;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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
import java.util.Map;

/**
 * A2A 端点（PLAN-A2A）：
 * <ul>
 *   <li>{@code GET /.well-known/agent-card.json} — Agent Card（免鉴权，AuthFilter 白名单）</li>
 *   <li>{@code POST /a2a} — JSON-RPC 2.0：message/send、tasks/get、tasks/cancel（同步 JSON）</li>
 *   <li>{@code POST /a2a}（Accept: text/event-stream）— message/stream（SSE）</li>
 *   <li>{@code POST /api/v1/himate/a2a/tasks/{taskId}/confirm} — 确认卡放行回传（需 Bearer）</li>
 * </ul>
 *
 * <p>总开关 {@code himate.a2a.enabled}（默认 true）：关闭时 /a2a 返回 404、Agent Card 不发布。
 */
@RestController
public class A2aController {

    private static final Logger log = LoggerFactory.getLogger(A2aController.class);

    private final A2aAgentCardService agentCardService;
    private final A2aTaskRunner runner;
    private final A2aTaskStore taskStore;
    private final HiMateService hiMateService;
    private final boolean enabled;

    public A2aController(A2aAgentCardService agentCardService, A2aTaskRunner runner, A2aTaskStore taskStore,
                         HiMateService hiMateService,
                         @Value("${himate.a2a.enabled:true}") boolean enabled) {
        this.agentCardService = agentCardService;
        this.runner = runner;
        this.taskStore = taskStore;
        this.hiMateService = hiMateService;
        this.enabled = enabled;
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
        out.put("protocolVersion", card.get("protocolVersion"));
        out.put("url", card.get("url"));
        out.put("agentCardUrl", request.getScheme() + "://" + request.getHeader("Host")
                + "/.well-known/agent-card.json");
        Object skills = card.get("skills");
        out.put("skillCount", skills instanceof java.util.List<?> l ? l.size() : 0);
        out.put("taskCount", taskStore.countAll());
        return out;
    }

    /** JSON-RPC 同步端点（需 Bearer）：message/send、tasks/get、tasks/cancel。 */
    @PostMapping(value = "/a2a", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> handle(@RequestBody String body) {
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
        try {
            return switch (req.method()) {
                case "message/send" -> rpc(JsonRpc.ok(id, sendMessage(req.params())));
                case "tasks/get" -> rpc(JsonRpc.ok(id, getTask(req.params())));
                case "tasks/cancel" -> rpc(JsonRpc.ok(id, cancelTask(req.params())));
                default -> rpc(JsonRpc.fail(id, JsonRpc.Codes.METHOD_NOT_FOUND, "Method not found"));
            };
        } catch (IllegalArgumentException e) {
            return rpc(JsonRpc.fail(id, JsonRpc.Codes.INVALID_PARAMS, e.getMessage()));
        } catch (Exception e) {
            log.error("A2A 内部错误: method={}", req.method(), e);
            return rpc(JsonRpc.fail(id, JsonRpc.Codes.INTERNAL, "Internal error"));
        }
    }

    /** message/stream（SSE）：客户端带 Accept: text/event-stream 时由 Spring 协商到本方法。 */
    @PostMapping(value = "/a2a", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter handleStream(@RequestBody String body) {
        if (!enabled) {
            throw new IllegalStateException("A2A disabled");
        }
        JsonRpc req = JSON.parseObject(body, JsonRpc.class);
        if (req == null || !"message/stream".equals(req.method())) {
            throw new IllegalArgumentException("method must be message/stream");
        }
        A2aTaskRunner.ChatRequestHolder holder = holder(req.params());
        SseEmitter emitter = new SseEmitter(0L);
        StreamCardAccept accept = new StreamCardAccept(emitter, req.id());
        String taskId = runner.startStream(holder, accept);
        accept.bind(taskId, holder.sessionId());
        return emitter;
    }

    /** 确认卡放行回传（需 Bearer）：body {confirmId, approve}。 */
    @PostMapping("/api/v1/himate/a2a/tasks/{taskId}/confirm")
    public Map<String, Object> confirm(@PathVariable String taskId, @RequestBody Map<String, Object> body) {
        if (!enabled) {
            return Map.of("ok", false, "error", "not_found");
        }
        String confirmId = body == null ? null : String.valueOf(body.get("confirmId"));
        boolean approve = body != null && Boolean.TRUE.equals(body.get("approve"));
        boolean ok = confirmId != null && runner.settleConfirm(confirmId, approve);
        return Map.of("ok", ok, "taskId", taskId);
    }
    // ==================== 内部 ====================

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
        return ResponseEntity.ok().contentType(new MediaType("application", "json", StandardCharsets.UTF_8))
                .body(JSON.toJSONString(r));
    }

    /** message/send：同步等终态。 */
    private Map<String, Object> sendMessage(Map<String, Object> params) {
        return runner.send(holder(params));
    }

    /** tasks/get：读 a2a_tasks 表。 */
    private Map<String, Object> getTask(Map<String, Object> params) {
        String id = taskIdOf(params);
        Map<String, Object> row = taskStore.find(id);
        if (row == null) {
            throw new IllegalArgumentException("Task not found");
        }
        return A2aProtocolMapper.task(id, String.valueOf(row.get("session_id")), String.valueOf(row.get("state")),
                (String) row.get("last_text"), (String) row.get("error"));
    }

    /** tasks/cancel。 */
    private Map<String, Object> cancelTask(Map<String, Object> params) {
        String id = taskIdOf(params);
        if (!runner.cancel(id)) {
            throw new IllegalArgumentException("Task not found");
        }
        Map<String, Object> row = taskStore.find(id);
        return A2aProtocolMapper.task(id, String.valueOf(row.get("session_id")), String.valueOf(row.get("state")),
                (String) row.get("last_text"), (String) row.get("error"));
    }

    /** params.id 校验（缺失或字面 "null" 拒绝）。 */
    private String taskIdOf(Map<String, Object> params) {
        String id = params == null ? null : String.valueOf(params.get("id"));
        if (id == null || id.isBlank() || "null".equals(id)) {
            throw new IllegalArgumentException("params.id is required");
        }
        return id;
    }

    /** params → ChatRequestHolder（sessionId 经 ensureSession 保证非空）。 */
    private A2aTaskRunner.ChatRequestHolder holder(Map<String, Object> params) {
        top.dddpeter.himate.model.ChatRequest request = A2aProtocolMapper.toChatRequest(params);
        String sessionId = top.dddpeter.himate.service.HiMateService.ensureSession(request.getSessionId());
        request.setSessionId(sessionId);
        return new A2aTaskRunner.ChatRequestHolder(request, sessionId);
    }
}
