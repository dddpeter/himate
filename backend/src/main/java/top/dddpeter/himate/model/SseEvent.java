package top.dddpeter.himate.model;

import com.alibaba.fastjson2.JSON;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * SSE 事件构建工具。
 *
 * <p>使用 {@link SseEmitter.SseEventBuilder} 而非手拼字符串，避免 {@code data:} 前缀重复。
 *
 * <p><b>编码要点</b>：SSE 通道（Spring 6.2 起）默认用 UTF-8 的 StringHttpMessageConverter
 * 写出字符串，但 <b>只注册了 String converter，没有 JSON converter</b>。因此若把 Map 直接当 data，
 * 会走不通且可能触发异常路径导致中文变 '?'。这里统一用 fastjson2 先把载荷序列化为 JSON 字符串，
 * 再交给 SSE 的 String converter 以 UTF-8 写出。
 *
 * <p>事件类型（name）：
 * <ul>
 *   <li>{@code text}        — 文本片段 {@code {content:"..."}}</li>
 *   <li>{@code tool_call}   — 工具调用开始 {@code {id,name,input}}</li>
 *   <li>{@code tool_result} — 工具调用结果 {@code {id,name,output}}</li>
 *   <li>{@code media}       — 媒体生成 {@code {type,fileUrl}}</li>
 *   <li>{@code round}       — agent 循环进入第 n 轮 LLM 调用 {@code {round}}，见 {@link #round}</li>
 *   <li>{@code usage}       — 本轮 token 用量（done 前推送）{@code {model,inputTokens,outputTokens,cachedTokens?,contextWindow?,rounds?}}</li>
 *   <li>{@code done}        — 流结束 {@code {sessionId}}</li>
 *   <li>{@code error}       — 错误 {@code {message,code,detail?}}；code ∈ SESSION_BUSY/
 *       FILE_PARSE/IMAGE_INVALID/UPSTREAM_PARAM_ERROR/UPSTREAM_FAIL/INTERNAL，
 *       detail 为上游原始错误 body（可缺省）</li>
 *   <li>{@code notice}      — 通知 {@code {type,...}}：type ∈ watching（观看接入，见 {@link #watching}）/
 *       compacting / compacted / compaction_failed（上下文自动压缩进度，载荷由 HiMateService 组装）</li>
 *   <li>{@code confirm_required} — 危险操作待确认 {@code {confirmId,description,kind}}，
 *       见 {@link #confirmRequired}</li>
 * </ul>
 */
public final class SseEvent {

    /** data 写出时显式指定 UTF-8 media type，双保险。 */
    private static final MediaType JSON_UTF8 =
            new MediaType("application", "json", StandardCharsets.UTF_8);

    private SseEvent() {}

    /** 构建 Spring SSE 事件：event:name + data:jsonString（UTF-8）。 */
    public static SseEmitter.SseEventBuilder of(String name, Object data) {
        String json = (data instanceof String s) ? s : JSON.toJSONString(data);
        return SseEmitter.event().name(name).data(json, JSON_UTF8);
    }

    public static SseEmitter.SseEventBuilder text(String content) {
        return of("text", Map.of("content", content));
    }

    public static SseEmitter.SseEventBuilder toolCall(String id, String name, String input) {
        return of("tool_call", Map.of("id", id, "name", name, "input", input == null ? "" : input));
    }

    public static SseEmitter.SseEventBuilder toolResult(String id, String name, String output) {
        return of("tool_result", Map.of("id", id, "name", name, "output", output == null ? "" : output));
    }

    /**
     * 技能加载事件（{@code skill}）：用户在发送时指定了技能（强制注入 system prompt）。
     * 前端在助手气泡上渲染技能卡，多窗口同步可见；随消息持久化由前端负责。
     */
    public static SseEmitter.SseEventBuilder skill(java.util.List<String> names) {
        return of("skill", Map.of("names", names, "source", "user"));
    }

    public static SseEmitter.SseEventBuilder media(String type, String fileUrl) {
        return of("media", Map.of("type", type, "fileUrl", fileUrl));
    }

    /**
     * 场景卡事件（PLAN-MEITUAN-COUPON）：{@code {type,data}}——工具返回场景信封时由
     * 编排层发出，前端按场景注册表渲染卡片；经 StreamHub 广播，观看窗口同步渲染。
     */
    public static SseEmitter.SseEventBuilder scene(String type, Object data) {
        return of("scene", Map.of("type", type == null ? "" : type, "data", data == null ? Map.of() : data));
    }

    /** 用量事件：本轮 token 统计（cachedTokens/contextWindow 服务端拿不到时不带该键）。 */
    public static SseEmitter.SseEventBuilder usage(java.util.Map<String, Object> data) {
        return of("usage", data);
    }

    /**
     * 轮次事件（{@code round}）：agent 循环进入第 n 轮 LLM 调用（每轮"思考→工具"算一轮，
     * 最终作答是最后一轮）。在每轮请求构建时发出，先于该轮任何 token；前端实时展示"第 N 轮"。
     * 完成时的权威轮数随 usage 事件 payload（{@code rounds} 键）一并下发。
     */
    public static SseEmitter.SseEventBuilder round(int round) {
        return of("round", Map.of("round", round));
    }

    public static SseEmitter.SseEventBuilder done(String sessionId) {
        return of("done", Map.of("sessionId", sessionId));
    }

    /** 错误事件（带类型化错误码，前端按 code 区分提示与重试策略）。 */
    public static SseEmitter.SseEventBuilder error(String message) {
        return error(message, "INTERNAL");
    }

    public static SseEmitter.SseEventBuilder error(String message, String code) {
        return error(message, code, null);
    }

    /**
     * 错误事件（带原始错误详情）：message 是面向用户的可读文案，detail 携带上游原始错误
     * body（可空），前端折叠展示用于排障。
     */
    public static SseEmitter.SseEventBuilder error(String message, String code, String detail) {
        Map<String, String> data = new java.util.LinkedHashMap<>();
        data.put("message", message == null ? "" : message);
        data.put("code", code);
        if (detail != null && !detail.isBlank()) {
            data.put("detail", detail);
        }
        return of("error", data);
    }

    /** 通知事件：观看模式（携带发起端消息 id，观看端复用同一 id 保证合并去重）。 */
    public static SseEmitter.SseEventBuilder watching(String userMessageId, String assistantId, String userMessage) {
        return of("notice", Map.of(
                "type", "watching",
                "userMessageId", userMessageId == null ? "" : userMessageId,
                "assistantId", assistantId == null ? "" : assistantId,
                "userMessage", userMessage == null ? "" : userMessage));
    }

    /**
     * 危险操作确认请求（{@code confirm_required}）：工具在等待用户放行，阻塞中。
     * 前端在聊天窗口里渲染确认卡；回执走 {@code POST /tools/shell/{confirmId}}。
     */
    public static SseEmitter.SseEventBuilder confirmRequired(String confirmId, String description, String kind) {
        return of("confirm_required", Map.of(
                "confirmId", confirmId == null ? "" : confirmId,
                "description", description == null ? "" : description,
                "kind", kind == null ? "shell" : kind));
    }
}
