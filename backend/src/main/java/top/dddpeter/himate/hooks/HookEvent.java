package top.dddpeter.himate.hooks;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

/**
 * Hook 事件 payload 组装（PLAN-HOOKS）：字段名与 Claude Code 官方 schema 一字不差——
 * hook 脚本跨 agent 复用的前提（session_id/transcript_path/cwd/hook_event_name/
 * tool_name/tool_input/tool_use_id/prompt/tool_response/stop_hook_active）。
 *
 * <p>差异点（有意的）：{@code transcript_path} 恒空串（HiMate 持久层无 artifact 路径可暴露，
 * dsh 同款）；额外注入 {@code HIMATE_SESSION_ID} 环境变量（见 HookRunner）。
 * stdin 尾换行保留（CC 口径）。
 */
public final class HookEvent {

    public static final String SESSION_START = "SessionStart";
    public static final String USER_PROMPT_SUBMIT = "UserPromptSubmit";
    public static final String PRE_TOOL_USE = "PreToolUse";
    public static final String POST_TOOL_USE = "PostToolUse";
    public static final String STOP = "Stop";

    private HookEvent() {
    }

    /** UserPromptSubmit：{@code {prompt}}。 */
    public static String userPromptSubmit(String sessionId, String cwd, String prompt) {
        JSONObject o = base(USER_PROMPT_SUBMIT, sessionId, cwd);
        o.put("prompt", prompt == null ? "" : prompt);
        return finish(o);
    }

    /** SessionStart：{@code {source}}（HiMate 无 resume/source 细分，恒 "startup"）。 */
    public static String sessionStart(String sessionId, String cwd, String source) {
        JSONObject o = base(SESSION_START, sessionId, cwd);
        o.put("source", source == null ? "startup" : source);
        return finish(o);
    }

    /** PreToolUse：{@code {tool_name, tool_input, tool_use_id}}。 */
    public static String preToolUse(String sessionId, String cwd, String toolName,
                                    String toolInputJson, String toolUseId) {
        JSONObject o = toolBase(PRE_TOOL_USE, sessionId, cwd, toolName, toolInputJson, toolUseId);
        return finish(o);
    }

    /** PostToolUse：PreToolUse 字段 + {@code tool_response}（截断由调用方负责）。 */
    public static String postToolUse(String sessionId, String cwd, String toolName,
                                     String toolInputJson, String toolUseId, String toolResponse) {
        return postToolUse(sessionId, cwd, toolName, toolInputJson, toolUseId, toolResponse, null);
    }

    /**
     * PostToolUse（改写审计双存）：{@code tool_input} 为生效参数；originalInput 非 null 时
     * 额外带 {@code original_tool_input}（HiMate 扩展字段，CC schema 无此键，脚本可忽略）。
     */
    public static String postToolUse(String sessionId, String cwd, String toolName,
                                     String toolInputJson, String toolUseId, String toolResponse,
                                     String originalInputJson) {
        JSONObject o = toolBase(POST_TOOL_USE, sessionId, cwd, toolName, toolInputJson, toolUseId);
        o.put("tool_response", toolResponse == null ? "" : toolResponse);
        if (originalInputJson != null) {
            o.put("original_tool_input", toolInput(originalInputJson));
        }
        return finish(o);
    }

    /** Stop：{@code {stop_hook_active:false}}（v2 无自动续跑，恒 false；block 建议仅审计）。 */
    public static String stop(String sessionId, String cwd) {
        JSONObject o = base(STOP, sessionId, cwd);
        o.put("stop_hook_active", false);
        return finish(o);
    }

    private static JSONObject base(String eventName, String sessionId, String cwd) {
        JSONObject o = new JSONObject();
        o.put("session_id", sessionId == null ? "" : sessionId);
        o.put("transcript_path", "");
        o.put("cwd", cwd == null ? "" : cwd);
        o.put("hook_event_name", eventName);
        return o;
    }

    private static JSONObject toolBase(String eventName, String sessionId, String cwd, String toolName,
                                       String toolInputJson, String toolUseId) {
        JSONObject o = base(eventName, sessionId, cwd);
        o.put("tool_name", toolName == null ? "" : toolName);
        o.put("tool_input", toolInput(toolInputJson));
        o.put("tool_use_id", toolUseId == null ? "" : toolUseId);
        return o;
    }

    /** tool_input 保持内嵌 JSON 对象（不二次转义成字符串）；解析失败按空对象（宽容）。 */
    private static Object toolInput(String json) {
        if (json == null || json.isBlank()) {
            return new JSONObject();
        }
        try {
            return JSON.parseObject(json);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /** 序列化 + CC 口径的 stdin 尾换行。 */
    private static String finish(JSONObject o) {
        return JSON.toJSONString(o) + "\n";
    }
}
