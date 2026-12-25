package top.dddpeter.himate.model;

import com.alibaba.fastjson2.JSON;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.util.List;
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
 *   <li>{@code tool_call}   — 工具调用开始 {@code {id,name,input,round?}}（媒体等单步链路无 round）</li>
 *   <li>{@code tool_result} — 工具调用结果 {@code {id,name,output,durationMs?}}</li>
 *   <li>{@code thinking}    — 原生思考流片段 {@code {content}}（onPartialThinking 转发）</li>
 *   <li>{@code round_stat}  — 一轮 LLM 调用完成的小计 {@code {round,inputTokens?,outputTokens?,durationMs?}}</li>
 *   <li>{@code progress}    — 搜索/抓取预算进度 {@code {searchUsed,searchMax,fetchUsed,fetchMax}}（-1=不生效）</li>
 *   <li>{@code media}       — 媒体生成 {@code {type,fileUrl}}</li>
 *   <li>{@code round}       — agent 循环进入第 n 轮 LLM 调用 {@code {round}}，见 {@link #round}</li>
 *   <li>{@code usage}       — 本轮 token 用量（done 前推送）
 *       {@code {model,provider?,providerColor?,inputTokens,outputTokens,cachedTokens?,contextWindow?,rounds?}}
 *       （provider/providerColor 提供商徽章用，无档案时缺省）</li>
 *   <li>{@code done}        — 流结束 {@code {sessionId}}</li>
 *   <li>{@code error}       — 错误 {@code {message,code,detail?}}；code ∈ SESSION_BUSY/
 *       FILE_PARSE/IMAGE_INVALID/UPSTREAM_PARAM_ERROR/UPSTREAM_FAIL/INTERNAL，
 *       detail 为上游原始错误 body（可缺省）</li>
 *   <li>{@code notice}      — 通知 {@code {type,...}}：type ∈ watching（观看接入，见 {@link #watching}）/
 *       compacting / compacted / compaction_failed（上下文自动压缩进度，载荷由 HiMateService 组装）</li>
 *   <li>{@code confirm_required} — 危险操作待确认 {@code {confirmId,description,kind}}，
 *       见 {@link #confirmRequired}</li>
 *   <li>{@code interjection_undelivered} — 插话未送达 {@code {texts:[...]}}，见 {@link #interjectionUndelivered}</li>
 *   <li>{@code todo}       — 会话任务清单全量快照 {@code {batches:[{batchId,closedAt?,items:[…]}]}}
 *       （todo_write 落库成功后推送，全量替换语义，见 {@link #todo}）</li>
 *   <li>{@code hook}       — hook 执行轨迹 {@code {event,subject,rank,reason?,durationMs?}}，
 *       见 {@link #hook}</li>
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

    /** tool_call：{@code round} = 发生时的 agent 轮次（前端按轮分组展示轨迹）。 */
    public static SseEmitter.SseEventBuilder toolCall(String id, String name, String input, int round) {
        return of("tool_call", Map.of("id", id, "name", name, "input", input == null ? "" : input, "round", round));
    }

    /** tool_call（无轮次标注）：单步链路（媒体生成）用，前端不渲染轮组头。 */
    public static SseEmitter.SseEventBuilder toolCall(String id, String name, String input) {
        return of("tool_call", Map.of("id", id, "name", name, "input", input == null ? "" : input));
    }

    /** tool_result：{@code durationMs} = 工具执行耗时（毫秒；起点缺失时为 null）。 */
    public static SseEmitter.SseEventBuilder toolResult(String id, String name, String output, Long durationMs) {
        return toolResult(id, name, output, durationMs, null);
    }

    /** tool_result（带生效参数）：hook 改写生效时 input=改写后参数，前端覆盖 tool_call 阶段原参。 */
    public static SseEmitter.SseEventBuilder toolResult(String id, String name, String output, Long durationMs,
                                                        String effectiveInput) {
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("id", id);
        data.put("name", name);
        data.put("output", output == null ? "" : output);
        if (durationMs != null) {
            data.put("durationMs", durationMs);
        }
        if (effectiveInput != null) {
            data.put("input", effectiveInput);
        }
        return of("tool_result", data);
    }

    /**
     * 思考流事件（{@code thinking}）：推理模型的原生思考片段（onPartialThinking 转发，
     * 之前该通道被丢弃）。前端累积后与 {@code <think>} 内联拆分并列展示。
     */
    public static SseEmitter.SseEventBuilder thinking(String content) {
        return of("thinking", Map.of("content", content == null ? "" : content));
    }

    /**
     * 轮次统计事件（{@code round_stat}）：一轮 LLM 调用完成时的耗时与 token 小计
     * （onIntermediateResponse 携带该轮响应元数据）。inputTokens/outputTokens 上游
     * 未返回时为 null；前端用于 ToolTrace 按轮分组的小计展示。
     */
    public static SseEmitter.SseEventBuilder roundStat(int round, Long inputTokens, Long outputTokens,
                                                       Long durationMs) {
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("round", round);
        if (inputTokens != null) {
            data.put("inputTokens", inputTokens);
        }
        if (outputTokens != null) {
            data.put("outputTokens", outputTokens);
        }
        if (durationMs != null) {
            data.put("durationMs", durationMs);
        }
        return of("round_stat", data);
    }

    /**
     * 预算进度事件（{@code progress}）：搜索/网页抓取的已用次数与上限（-1 = 该预算
     * 不在本链路生效，前端不展示对应进度），外加工具轮数预算（roundsUsed/roundsMax，
     * PLAN-LONG-TASK）。在工具执行完成后广播。
     */
    public static SseEmitter.SseEventBuilder progress(int searchUsed, int searchMax, int fetchUsed, int fetchMax,
                                                      int roundsUsed, int roundsMax) {
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("searchUsed", searchUsed);
        data.put("searchMax", searchMax);
        data.put("fetchUsed", fetchUsed);
        data.put("fetchMax", fetchMax);
        data.put("roundsUsed", roundsUsed);
        data.put("roundsMax", roundsMax);
        return of("progress", data);
    }

    /**
     * 技能加载事件（{@code skill}）：用户在发送时指定了技能（强制注入 system prompt）。
     * 前端在助手气泡上渲染技能卡，多窗口同步可见；随消息持久化由前端负责。
     */
    public static SseEmitter.SseEventBuilder skill(java.util.List<String> names) {
        return of("skill", Map.of("names", names, "source", "user"));
    }

    /**
     * 插话未送达事件（{@code interjection_undelivered}）：流正常收尾时，若有插话
     * 在最终作答轮注入（没有下一轮可携带，从未到达模型），摘队列时挑出来下发。
     * 载荷 {@code {items:[{id,text},...]}}（票据制：id 与 interjected 事件同源，前端按 id 对账）；
     * 前端把对应气泡标记「未送达」并把文本转正式消息补发。
     */
    public static SseEmitter.SseEventBuilder interjectionUndelivered(
            java.util.List<top.dddpeter.himate.service.AssistantRegistry.UndeliveredInterjection> items) {
        var payload = new java.util.ArrayList<java.util.Map<String, Object>>();
        for (var it : items) {
            payload.add(java.util.Map.of("id", it.id(), "text", it.text()));
        }
        return of("interjection_undelivered", Map.of("items", payload));
    }

    /**
     * plan 模式计划存档事件（{@code plan_saved}，PLAN-PLAN-MODE-AUTOSAVE）：「只出计划」回合
     * 收口后服务端把计划落盘到项目 docs/plans/，载荷带绝对路径，前端 toast 展示。
     */
    public static SseEmitter.SseEventBuilder planSaved(String path) {
        return of("plan_saved", Map.of("planPath", path));
    }

    /**
     * 子代理过程事件（{@code subagent}）：子代理（scout/worker）的工具调用与轮次输出转发。
     *
     * <p>载荷 {@code {workerId,tier,subRound,subKind,text?,toolId?,toolName?,input?,output?,durationMs?,done?,status?}}：
     * <ul>
     *   <li>{@code kind=tool} —— 一次工具调用（{@code toolId} 配对 call/result，{@code done} 标记是否结束）；</li>
     *   <li>{@code kind=turn} —— 子代理某一轮的模型输出（{@code text}，轮次号 {@code subRound}）；</li>
     *   <li>{@code kind=final} —— 子代理终态（{@code status} 为 done/failed/timeout）。</li>
     * </ul>
     *
     * <p>轮次号用 {@code subRound} 而非 {@code round}：{@code round} 在本项目已是主链路
     * agent 轮次的字段名（usage/round 事件共用），混用会让前端分不清是主会话还是子代理的轮次。
     *
     * <p>前端据此把子代理过程渲染成<b>独立折叠组</b>（默认收起）——子代理动辄十几轮，
     * 混进主会话时间线会淹没主会话自己的推理脉络。
     */
    public static SseEmitter.SseEventBuilder subagent(String workerId, String tier, Integer round, String kind,
                                                      Map<String, Object> extra) {
        return of("subagent", subagentPayload(workerId, tier, round, kind, extra));
    }

    /**
     * 子代理事件载荷（可测形态）：{@link #subagent} 的载荷部分单独暴露，
     * 便于单测直接断言字段（{@code SseEventBuilder} 不暴露 data 内容，只能靠实发验证）。
     */
    public static Map<String, Object> subagentPayload(String workerId, String tier, Integer round, String kind,
                                                       Map<String, Object> extra) {
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("workerId", workerId == null ? "" : workerId);
        data.put("tier", tier == null ? "" : tier);
        data.put("subRound", round == null ? 0 : round);
        data.put("subKind", kind == null ? "" : kind);
        if (extra != null) {
            data.putAll(extra);
        }
        return data;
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

    /**
     * 插话上屏广播（{@code interjected}）：interject 受理成功即经 hub 发到所有订阅端——
     * 插话气泡不再只写在插话端本地（多端同会话画面分叉治根）。载荷 {@code {id,round,text}}：
     * id 为插话票据（前端气泡按它对账，同文本多条不再误配），text 为用户原文（不带上模型
     * 前缀，展示口径与插话端本地一致），round 为当前所在轮，观看端据此走与插话端一致的
     * consumed 判定。
     */
    public static SseEmitter.SseEventBuilder interjected(String id, int round, String text) {
        return of("interjected", Map.of("id", id, "round", round, "text", text));
    }

    public static SseEmitter.SseEventBuilder done(String sessionId) {
        return of("done", Map.of("sessionId", sessionId));
    }

    /**
     * 流结束（用户叫停）：{@code stopped=true} 让所有订阅端落「用户已终止」语义。
     * 叫停事件不能缺——订阅端没有终态信号时会把空正文渲染成「(回复为空)」空气泡。
     */
    public static SseEmitter.SseEventBuilder done(String sessionId, boolean stopped) {
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("sessionId", sessionId);
        if (stopped) {
            data.put("stopped", true);
        }
        return of("done", data);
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
        return error(message, code, detail, null);
    }

    /**
     * 错误事件（带扩展键）：BUDGET_EXHAUSTED 等需要额外载荷（rounds/roundsMax/autoResume）
     * 的错误用此变体；extras 的键并入顶层 payload。
     */
    public static SseEmitter.SseEventBuilder error(String message, String code, String detail,
                                                   java.util.Map<String, Object> extras) {
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("message", message == null ? "" : message);
        data.put("code", code);
        if (detail != null && !detail.isBlank()) {
            data.put("detail", detail);
        }
        if (extras != null) {
            data.putAll(extras);
        }
        return of("error", data);
    }

    /** 通知事件：观看模式（携带发起端消息 id，观看端复用同一 id 保证合并去重）。
     *  userFiles 为发起端附件清单（name/path/kind，可空列表）：观看端据此重建附件气泡
     *  （图片内联预览 + 文档卡），访问 url 由前端按 kind 拼 /files/（2026-12-12）。 */
    public static SseEmitter.SseEventBuilder watching(String userMessageId, String assistantId, String userMessage,
            List<Map<String, String>> userFiles) {
        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("type", "watching");
        data.put("userMessageId", userMessageId == null ? "" : userMessageId);
        data.put("assistantId", assistantId == null ? "" : assistantId);
        data.put("userMessage", userMessage == null ? "" : userMessage);
        data.put("userFiles", userFiles == null ? List.of() : userFiles);
        return of("notice", data);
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

    /**
     * 任务清单事件（{@code todo}）：todo_write 落库成功后的全量快照
     * {@code {batches:[{batchId,closedAt?,items:[{id,content,status,priority?,startedAt?,endedAt?,removedAt?}]}]}}。
     * 全量替换语义（无增量），前端整体覆盖渲染；走 StreamHub.sendProcess 时快照键固定为
     * "todo"（覆盖式，观看端重放只带最新一条，与 round/progress 同构）。
     * PLAN-TASK-RAIL：批次结构——当前批在前（closedAt 为 null），已封批按 closed_at 倒序。
     */
    public static SseEmitter.SseEventBuilder todo(List<Map<String, Object>> batches) {
        return of("todo", Map.of("batches", batches == null ? List.of() : batches));
    }

    /**
     * hook 执行轨迹事件（PLAN-HOOKS，{@code hook}）：hook 脚本执行完成时透出，
     * 前端思考过程区渲染决策轨迹。载荷 {@code {event,subject,rank,reason?,notice?,durationMs}}：
     * event 为官方事件名（SessionStart/UserPromptSubmit/PreToolUse/PostToolUse/Stop），
     * subject 为匹配主体（工具名/source，可空），rank ∈ deny/ask/allow/none，
     * notice 为非阻断提示（如 v2.1「hook 请求改写工具参数，本版本未生效」）。
     */
    public static SseEmitter.SseEventBuilder hook(String event, String subject, String rank,
                                                  String reason, Long durationMs) {
        return hook(event, subject, rank, reason, null, durationMs);
    }

    /** 同上，带 notice 提示字段（v2.1 updatedInput 告警等非阻断提示）。 */
    public static SseEmitter.SseEventBuilder hook(String event, String subject, String rank,
                                                  String reason, String notice, Long durationMs) {
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("event", event == null ? "" : event);
        data.put("subject", subject == null ? "" : subject);
        data.put("rank", rank == null ? "none" : rank);
        if (reason != null && !reason.isBlank()) {
            data.put("reason", reason);
        }
        if (notice != null && !notice.isBlank()) {
            data.put("notice", notice);
        }
        if (durationMs != null) {
            data.put("durationMs", durationMs);
        }
        return of("hook", data);
    }
}
