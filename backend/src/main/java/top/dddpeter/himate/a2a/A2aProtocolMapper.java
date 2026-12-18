package top.dddpeter.himate.a2a;

import top.dddpeter.himate.model.ChatRequest;
import top.dddpeter.himate.skills.Skill;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A2A ⇄ HiMate 类型转译（PLAN-A2A / PLAN-A2A-V1 #1）：协议细节只在本类与 {@link JsonRpc} 出现。
 *
 * <p>入向（宽容）：A2A Message → {@link ChatRequest}，v1.0 Part（无 kind）与 v0.3 Part（kind:text）都认，
 * role 同时接受 ROLE_USER 与 user，contextId 接受 Message 内与 params 顶层两处。
 * 出向（严格 v1.0）：Task / StreamResponse 事件，Part 按成员存在性判别（无 kind），
 * send 响应为 {@code {"task":…}} / {@code {"message":…}} oneof，时间戳 ISO-8601 UTC 毫秒。
 */
public final class A2aProtocolMapper {

    private static final DateTimeFormatter ISO_MS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private A2aProtocolMapper() {
    }

    /** A2A Message → ChatRequest；文本为空或含非 text part 抛 IllegalArgumentException（映射 -32602）。 */
    public static ChatRequest toChatRequest(Map<String, Object> params) {
        if (params == null || !(params.get("message") instanceof Map<?, ?> msg)) {
            throw new IllegalArgumentException("params.message is required");
        }
        String role = str(msg.get("role"));
        if (role != null && !isUserRole(role)) {
            throw new IllegalArgumentException("message.role must be user");
        }
        if (msg.get("parts") instanceof List<?> parts) {
            for (Object o : parts) {
                if (o instanceof Map<?, ?> p && !JsonRpc.isTextPart(p)) {
                    throw new IllegalArgumentException("file/data parts are not supported");
                }
            }
        }
        String text = JsonRpc.textOf(params);
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("message.parts must contain a text part");
        }
        ChatRequest req = new ChatRequest();
        req.setMessage(text);
        String contextId = str(msg.get("contextId"));
        if (contextId == null || contextId.isBlank()) {
            contextId = str(params.get("contextId"));
        }
        if (contextId != null && !contextId.isBlank()) {
            req.setSessionId(contextId);
        }
        if (msg.get("metadata") instanceof Map<?, ?> meta) {
            String modelId = str(meta.get("modelId"));
            if (modelId != null && !modelId.isBlank()) {
                req.setModelId(modelId);
            }
            String chatMode = str(meta.get("chatMode"));
            if (chatMode != null && !chatMode.isBlank()) {
                req.setChatMode(chatMode);
            }
            if (meta.get("skills") instanceof List<?> sk) {
                List<String> names = new ArrayList<>();
                for (Object s : sk) {
                    if (s != null) {
                        names.add(String.valueOf(s));
                    }
                }
                if (!names.isEmpty()) {
                    req.setSkills(names);
                }
            }
        }
        return req;
    }

    /** v1.0 Task 对象：id/contextId/status{state,timestamp[,message]} + 可选 artifacts。 */
    public static Map<String, Object> task(String id, String contextId, String state, String text, String error) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("contextId", contextId);
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("state", state);
        status.put("timestamp", nowIso());
        if (error != null && !error.isBlank()) {
            status.put("message", agentMessage(error, contextId));
        }
        m.put("status", status);
        if (text != null && !text.isBlank()) {
            m.put("artifacts", List.of(artifact(text)));
        }
        return m;
    }

    /** v1.0 SendMessageResponse oneof：有 status+id 的是 Task，否则当 Message。 */
    public static Map<String, Object> sendMessageResponse(Map<String, Object> payload) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (payload != null && payload.get("status") != null && payload.get("id") != null) {
            m.put("task", payload);
        } else {
            m.put("message", payload);
        }
        return m;
    }

    /** v1.0 statusUpdate 事件（message/stream 推送；终态后由调用方追加 SSE 注释 ": done"）。 */
    public static Map<String, Object> statusUpdate(String taskId, String contextId, String state, boolean finalEvent) {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("state", state);
        status.put("timestamp", nowIso());
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("taskId", taskId);
        update.put("contextId", contextId);
        update.put("status", status);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("statusUpdate", update);
        return m;
    }

    /** v1.0 artifactUpdate 事件（正文增量）。 */
    public static Map<String, Object> artifactUpdate(String taskId, String contextId, String delta, boolean append) {
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("taskId", taskId);
        update.put("contextId", contextId);
        update.put("artifact", artifact(delta));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("artifactUpdate", update);
        return m;
    }

    /** input-required 状态事件（确认卡：携带 confirmId 与描述，客户端回传放行）。 */
    public static Map<String, Object> inputRequired(String taskId, String contextId,
                                                    String confirmId, String description) {
        Map<String, Object> m = statusUpdate(taskId, contextId, JsonRpc.States.INPUT_REQUIRED, false);
        @SuppressWarnings("unchecked")
        Map<String, Object> status = (Map<String, Object>) ((Map<String, Object>) m.get("statusUpdate")).get("status");
        Map<String, Object> msg = agentMessage(description == null ? "" : description, contextId);
        msg.put("metadata", Map.of("confirmId", confirmId));
        status.put("message", msg);
        return m;
    }

    /** ISO-8601 UTC 毫秒时间戳（A2A v1.0）。 */
    public static String nowIso() {
        return ISO_MS.format(Instant.now());
    }

    private static Map<String, Object> artifact(String text) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("artifactId", "a-1");
        a.put("parts", List.of(textPart(text)));
        return a;
    }

    /** v1.0 text Part：成员存在性判别，无 kind。 */
    static Map<String, Object> textPart(String text) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("text", text);
        p.put("mediaType", "text/plain");
        return p;
    }

    private static Map<String, Object> agentMessage(String text, String contextId) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", JsonRpc.Roles.AGENT);
        msg.put("parts", List.of(textPart(text)));
        msg.put("messageId", java.util.UUID.randomUUID().toString());
        if (contextId != null) {
            msg.put("contextId", contextId);
        }
        return msg;
    }

    private static boolean isUserRole(String role) {
        return JsonRpc.Roles.USER.equals(role) || "user".equals(role);
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    /** Agent Card 的 skills 段：内置能力 + 已启用技能。 */
    public static List<Map<String, Object>> skills(List<Skill> activeSkills) {
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(skill("chat", "对话与任务执行", "自由对话、意图路由、工具调用与任务执行", "chat"));
        out.add(skill("research", "联网调研", "SearXNG/Tavily 双引擎搜索，输出带来源的结构化报告", "research"));
        out.add(skill("doc-qa", "文档问答", "PDF/Word/PPT/TXT 上传解析与多轮追问", "document"));
        out.add(skill("image-gen", "图片生成", "SenseNova 文生图，产物本地化", "image"));
        out.add(skill("ppt-gen", "PPT 生成", "LLM 大纲 + Apache POI 渲染 .pptx", "ppt"));
        out.add(skill("file-ops", "文件操作", "read/write/edit/list/grep 内置工具，限定允许目录", "file"));
        out.add(skill("shell", "本地命令执行", "三层安全门 + 危险命令人工确认", "shell"));
        for (Skill s : activeSkills) {
            if (s == null || s.name() == null) {
                continue;
            }
            String desc = s.description() == null ? "" : s.description();
            out.add(skill("skill-" + s.name(), s.name(), desc, "skill"));
        }
        return out;
    }

    private static Map<String, Object> skill(String id, String name, String description, String tag) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", name);
        m.put("description", description);
        m.put("tags", List.of(tag));
        return m;
    }
}
