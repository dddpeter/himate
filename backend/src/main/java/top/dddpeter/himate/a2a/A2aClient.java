package top.dddpeter.himate.a2a;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import top.dddpeter.himate.web.UrlGuard;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * A2A 出站客户端（PLAN-A2A-V1 #15）：himate 主动调别的 agent。
 *
 * <p>安全：①SSRF——复用 {@link UrlGuard}（web_fetch 同款判定，禁环回/私网/元数据），且**不跟随重定向**
 * （校验只覆盖本 URL，302 可能落到内网）；②出站脱敏（#8）——邮箱与常见凭证形态替换为占位符；
 * ③对端只从 {@link A2aPeerStore} 已配置的出站表取，模型不能传任意 URL 调 call（discover 除外，它只读 Card）。
 *
 * <p>wire 走 v1.0（{@code SendMessage} + messageId + contextId 在 Message 内）；对端回复宽容解析
 * （{@code task}/{@code message} oneof 与裸 Task 都认，v0.3 回复也能读）。
 */
@Service
public class A2aClient {

    private static final Logger log = LoggerFactory.getLogger(A2aClient.class);

    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}");
    private static final Pattern BEARER = Pattern.compile("(?i)bearer\\s+[A-Za-z0-9._\\-]{16,}");
    private static final Pattern API_KEY = Pattern.compile(
            "(?i)\\b(sk|pk|api[_-]?key|token)[-_]?[A-Za-z0-9]{16,}\\b");
    private static final Pattern SECRET_KV = Pattern.compile(
            "(?i)(api[_-]?key|secret|password|token)\\s*[=:]\\s*[^\\s,;\"']{8,}");

    private final A2aPeerStore peerStore;
    private final UrlGuard urlGuard;
    private final HttpClient http;
    private final int timeoutSeconds;

    public A2aClient(A2aPeerStore peerStore,
                     @Value("${himate.a2a.outbound-timeout-seconds:120}") int timeoutSeconds) {
        this.peerStore = peerStore;
        this.urlGuard = new UrlGuard();
        this.timeoutSeconds = timeoutSeconds;
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    /** 是否有启用的出站对端（AssistantRegistry 条件注册用）。 */
    public boolean hasEnabledPeers() {
        return !peerStore.listEnabledOutbound().isEmpty();
    }

    /** a2aDiscover：拉对端 Agent Card 并摘要（url 由模型给出，只读 Card，不调任务）。 */
    public String discover(String url) {
        URI base = urlGuard.check(url);
        String cardUrl = base.toString().replaceAll("/+$", "") + "/.well-known/agent-card.json";
        try {
            HttpResponse<String> resp = http.send(HttpRequest.newBuilder(URI.create(cardUrl))
                    .timeout(Duration.ofSeconds(Math.min(timeoutSeconds, 30))).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                return "Error: discovery failed — HTTP " + resp.statusCode() + " from " + cardUrl;
            }
            JSONObject card = JSON.parseObject(resp.body());
            StringBuilder sb = new StringBuilder();
            sb.append("Agent: ").append(card.getString("name")).append('\n');
            sb.append("Description: ").append(card.getString("description")).append('\n');
            sb.append("URL: ").append(card.getString("url")).append('\n');
            Object ifaces = card.get("supportedInterfaces");
            sb.append("Protocol: ").append(ifaces == null ? card.getString("protocolVersion") + " (pre-1.0 card)"
                    : ifaces.toString()).append('\n');
            JSONObject caps = card.getJSONObject("capabilities");
            sb.append("Streaming: ").append(caps != null && caps.getBooleanValue("streaming"))
                    .append("  Auth required: ").append(card.get("security") != null).append('\n');
            List<Object> skills = card.getList("skills", Object.class);
            sb.append("Skills (").append(skills == null ? 0 : skills.size()).append("):");
            if (skills != null) {
                int n = 0;
                for (Object s : skills) {
                    if (n++ >= 20) {
                        break;
                    }
                    if (s instanceof Map<?, ?> m) {
                        sb.append("\n  - ").append(m.get("name")).append(": ").append(m.get("description"));
                    }
                }
            }
            return sb.toString();
        } catch (IllegalArgumentException e) {
            return "Error: " + e.getMessage();
        } catch (Exception e) {
            return "Error: could not reach " + cardUrl + " — " + e.getMessage();
        }
    }

    /** a2aCall：向已配置对端发 SendMessage，返回回复文本（含 contextId 与状态头）。 */
    public String call(String agent, String message, String contextId) {
        Map<String, Object> peer = peerStore.findOutbound(agent);
        if (peer == null || !((Number) peer.get("enabled")).equals(1)) {
            return "Error: unknown or disabled agent '" + agent + "'. Configure it in A2A outbound peers first.";
        }
        String url = String.valueOf(peer.get("url"));
        try {
            URI rpc = urlGuard.check(url);
            String ctx = contextId == null || contextId.isBlank() ? "ctx-" + UUID.randomUUID().toString()
                    .substring(0, 16) : contextId;
            String safe = redactOutbound(message);
            JSONObject textPart = new JSONObject();
            textPart.put("text", safe);
            textPart.put("mediaType", "text/plain");
            JSONObject msg = new JSONObject();
            msg.put("role", JsonRpc.Roles.USER);
            msg.put("parts", List.of(textPart));
            msg.put("messageId", UUID.randomUUID().toString());
            msg.put("contextId", ctx);
            JSONObject params = new JSONObject();
            params.put("message", msg);
            JSONObject body = new JSONObject();
            body.put("jsonrpc", "2.0");
            body.put("id", "task-" + UUID.randomUUID().toString().substring(0, 16));
            body.put("method", "SendMessage");
            body.put("params", params);
            HttpRequest.Builder rb = HttpRequest.newBuilder(rpc)
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json")
                    .header("A2A-Version", "1.0")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toJSONString()));
            Object token = peer.get("token");
            if (token != null && !String.valueOf(token).isBlank()) {
                rb.header("Authorization", "Bearer " + token);
            }
            HttpResponse<String> resp = http.send(rb.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 401 || resp.statusCode() == 403) {
                return "Error: peer '" + agent + "' rejected auth (HTTP " + resp.statusCode() + "). Check the token.";
            }
            if (resp.statusCode() == 429) {
                return "Error: peer '" + agent + "' rate limited us (HTTP 429). Retry later.";
            }
            if (resp.statusCode() / 100 != 2) {
                return "Error: call to '" + agent + "' failed — HTTP " + resp.statusCode() + ".";
            }
            JSONObject reply = JSON.parseObject(resp.body());
            JSONObject err = reply.getJSONObject("error");
            if (err != null) {
                return "Error: peer '" + agent + "' returned an error: " + err.getString("message");
            }
            JSONObject result = reply.getJSONObject("result");
            JSONObject payload = unwrap(result);
            String text = replyText(payload);
            String state = payload == null ? "" : payload.getString("state");
            JSONObject status = payload == null ? null : payload.getJSONObject("status");
            if (state == null && status != null) {
                state = status.getString("state");
            }
            String replyCtx = payload == null ? ctx : payload.getString("contextId");
            String shortState = state == null ? "" : state.replace("TASK_STATE_", "").replace('_', '-')
                    .toLowerCase();
            StringBuilder out = new StringBuilder("[").append(agent).append(" · context ").append(replyCtx);
            if (!shortState.isBlank()) {
                out.append(" · ").append(shortState);
            }
            out.append("]\n").append(text == null || text.isBlank() ? "(no text reply)" : text);
            if (JsonRpc.States.INPUT_REQUIRED.equals(state)) {
                out.append("\n\n(对端需要更多信息——带 context_id '").append(replyCtx).append("' 再次 a2aCall。)");
            }
            return out.toString();
        } catch (IllegalArgumentException e) {
            return "Error: " + e.getMessage();
        } catch (Exception e) {
            return "Error: call to '" + agent + "' failed — " + e.getMessage() + ".";
        }
    }

    /** a2aListPeers：已配置出站对端摘要。 */
    public String listPeers() {
        List<Map<String, Object>> peers = peerStore.listOutbound();
        if (peers.isEmpty()) {
            return "No outbound peers configured. Add them in Settings → A2A.";
        }
        StringBuilder sb = new StringBuilder("Configured peers (").append(peers.size()).append("):");
        for (Map<String, Object> p : peers) {
            sb.append("\n  - ").append(p.get("name")).append(": ").append(p.get("url"))
                    .append(" (enabled: ").append(p.get("enabled")).append(")");
        }
        return sb.toString();
    }

    // ==================== 内部 ====================

    /** v1.0 oneof 解包：{task} / {message}；裸 Task（v0.3）直接返回。 */
    static JSONObject unwrap(JSONObject result) {
        if (result == null) {
            return null;
        }
        JSONObject task = result.getJSONObject("task");
        if (task != null) {
            return task;
        }
        JSONObject message = result.getJSONObject("message");
        return message != null ? message : result;
    }

    /** 回复文本：artifacts 优先（最终产物），再 status.message，再裸 Message 的 parts。 */
    static String replyText(JSONObject payload) {
        if (payload == null) {
            return null;
        }
        List<Object> artifacts = payload.getList("artifacts", Object.class);
        if (artifacts != null) {
            for (Object a : artifacts) {
                String t = partsText(((JSONObject) a).getJSONArray("parts"));
                if (t != null && !t.isBlank()) {
                    return t;
                }
            }
        }
        JSONObject status = payload.getJSONObject("status");
        if (status != null) {
            String t = partsText(status.getJSONObject("message") == null ? null
                    : status.getJSONObject("message").getJSONArray("parts"));
            if (t != null && !t.isBlank()) {
                return t;
            }
        }
        return partsText(payload.getJSONArray("parts"));
    }

    private static String partsText(com.alibaba.fastjson2.JSONArray parts) {
        if (parts == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            JSONObject p = parts.getJSONObject(i);
            if (p != null && p.getString("text") != null) {
                sb.append(p.getString("text"));
            }
        }
        return sb.toString();
    }

    /** 出站脱敏（#8）：邮箱 + 常见凭证形态 → 占位符。 */
    static String redactOutbound(String text) {
        if (text == null) {
            return null;
        }
        String t = EMAIL.matcher(text).replaceAll("[redacted-email]");
        t = BEARER.matcher(t).replaceAll("Bearer [redacted]");
        t = API_KEY.matcher(t).replaceAll("[redacted-key]");
        return SECRET_KV.matcher(t).replaceAll("$1=[redacted]");
    }
}
