package top.dddpeter.himate.a2a;

import top.dddpeter.himate.model.ChatRequest;
import top.dddpeter.himate.skills.Skill;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A2A ⇄ HiMate 类型转译（PLAN-A2A）：协议细节只在本类与 {@link JsonRpc} 出现。
 *
 * <p>入向：A2A Message → {@link ChatRequest}（parts 拼接为 message，contextId 即 sessionId，
 * metadata 透传 modelId/chatMode/skills）。出向：HiMate 文本/状态 → A2A Task / 事件 Map。
 */
public final class A2aProtocolMapper {

    private A2aProtocolMapper() {
    }

    /** A2A Message → ChatRequest；文本为空或含非 text part 抛 IllegalArgumentException（映射 -32602）。 */
    public static ChatRequest toChatRequest(Map<String, Object> params) {
        if (params == null || !(params.get("message") instanceof Map<?, ?> msg)) {
            throw new IllegalArgumentException("params.message is required");
        }
        String role = str(msg.get("role"));
        if (role != null && !"user".equals(role)) {
            throw new IllegalArgumentException("message.role must be user");
        }
        if (msg.get("parts") instanceof List<?> parts) {
            for (Object o : parts) {
                if (o instanceof Map<?, ?> p && p.get("kind") != null && !"text".equals(str(p.get("kind")))) {
                    throw new IllegalArgumentException("file parts are not supported");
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

    /** A2A Task 对象（A2A 0.3.0 结构）：state + 可选 artifacts（正文）与 status.message（错误文案）。 */
    public static Map<String, Object> task(String id, String contextId, String state, String text, String error) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", "task");
        m.put("id", id);
        m.put("contextId", contextId);
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("state", state);
        if (error != null && !error.isBlank()) {
            status.put("message", agentMessage(error));
        }
        m.put("status", status);
        if (text != null && !text.isBlank()) {
            m.put("artifacts", List.of(Map.of("kind", "artifact", "artifactId", "a-1",
                    "parts", List.of(Map.of("kind", "text", "text", text)))));
        }
        return m;
    }

    /** status-update 事件（message/stream 推送；final=true 表示流结束）。 */
    public static Map<String, Object> statusUpdate(String taskId, String contextId, String state, boolean finalEvent) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", "status-update");
        m.put("taskId", taskId);
        m.put("contextId", contextId);
        m.put("status", Map.of("state", state));
        m.put("final", finalEvent);
        return m;
    }

    /** artifact-update 事件（正文增量；append=false 首块，true 后续）。 */
    public static Map<String, Object> artifactUpdate(String taskId, String contextId, String delta, boolean append) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", "artifact-update");
        m.put("taskId", taskId);
        m.put("contextId", contextId);
        m.put("artifact", Map.of("kind", "artifact", "artifactId", "a-1",
                "parts", List.of(Map.of("kind", "text", "text", delta))));
        m.put("append", append);
        return m;
    }

    /** input-required 状态事件（确认卡：携带 confirmId 与描述，客户端回传放行）。 */
    public static Map<String, Object> inputRequired(String taskId, String contextId,
                                                    String confirmId, String description) {
        Map<String, Object> m = statusUpdate(taskId, contextId, JsonRpc.States.INPUT_REQUIRED, false);
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("state", JsonRpc.States.INPUT_REQUIRED);
        status.put("message", agentMessage(description == null ? "" : description, confirmId));
        m.put("status", status);
        return m;
    }

    private static Map<String, Object> agentMessage(String text) {
        return agentMessage(text, null);
    }

    private static Map<String, Object> agentMessage(String text, String confirmId) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("kind", "message");
        msg.put("role", "agent");
        msg.put("parts", List.of(Map.of("kind", "text", "text", text)));
        if (confirmId != null) {
            msg.put("metadata", Map.of("confirmId", confirmId));
        }
        return msg;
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
