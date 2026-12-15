package top.dddpeter.himate.config;

import com.alibaba.fastjson2.JSONObject;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.LessonObservationStore;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 教训观察记录器（PLAN-LESSON-PIPELINE 阶段 1 捕获层，零 LLM——零 LLM 是铁律：
 * 捕获永远不花 token，蒸馏/注入才是 opt-in 分级）。
 *
 * <p>三个挂点：
 * <ul>
 *   <li><b>TOOL_ERROR</b>——工具装饰链<b>最外层</b>（{@link ToolRepetitionGuard} 外侧，
 *       plan 勘误后的定位：所有工具调用必经 {@code McpFirstToolProvider.provideTools}）：
 *       isError / 异常抛出 / 超时标记 → 落一条观察（错误类别 + 摘要 + 关键参数）；
 *       同签名后续成功 → {@link LessonObservationStore#markResolved} 配对
 *       （「错误→修复」对才是教训原材料，孤错误可能只是网络抖动）；</li>
 *   <li><b>USER_CORRECTION</b>——chat/chatStream 入口正则启发（不对/应该是/错了/重新），
 *       只记不判，蒸馏阶段取上下文；误报成本≈0（只是候选，确认卡人工过滤）；</li>
 *   <li><b>TEST_SIGNAL</b>——工具结果文本红信号（BUILD FAILURE / Tests run Failures&gt;0 /
 *       npm ERR!，模型跑 mvn/npm 的回执）——红绿序列是教训最强信号，红后同签名转绿
 *       同样走 markResolved 配对。</li>
 * </ul>
 *
 * <p><b>配对签名口径与 {@link ToolRepetitionGuard} 完全一致</b>（executeCommand 走命令族
 * 归一、其余走 JSON 归一）：熔断认为「同一条命令」的两次执行，观察也认为是同签名——
 * 改了代码重跑同一命令（指纹变化）正是配对要捕捉的「修复后成功」。
 *
 * <p><b>容错哲学</b>：观察是旁路——{@link ToolErrorObserver} 任何记录异常只 warn，
 * 结果与异常原样透传，绝不改变工具执行语义。
 */
@Component
public class LessonObservationRecorder {

    private static final Logger log = LoggerFactory.getLogger(LessonObservationRecorder.class);

    /**
     * 用户纠正启发正则（启发词来自 PLAN-LESSON-PIPELINE；「重新」排除「重新开始」，
     * 其余误报交蒸馏与确认卡过滤——零 LLM 只记不判）。
     */
    static final Pattern CORRECTION_HINT = Pattern.compile(
            "不对|应该是|写错|弄错|搞错|别这[么样]?写|不是这样|重新(?!开始)");

    /** 测试红信号：mvn（BUILD FAILURE / Tests run 汇总行失败数>0）与 npm（npm ERR!）。 */
    static final Pattern RED_TEST_SIGNAL = Pattern.compile(
            "BUILD FAILURE|npm ERR!|Tests\\s+run:.*(?:Failures|Errors):\\s*[1-9]");

    /** 待配对内存索引上限（session+签名）：超界新错误不配对——观察是尽力而为的旁路。 */
    private static final int MAX_PENDING_PAIRS = 4096;

    private final LessonObservationStore store;

    /**
     * 待配对签名（session \0 签名）：只让「本进程见过该签名报错」的成功执行发
     * markResolved UPDATE，避免每次工具成功都空扫 observations 表。
     */
    private final Set<String> pendingPair = ConcurrentHashMap.newKeySet();

    public LessonObservationRecorder(LessonObservationStore store) {
        this.store = store;
    }

    // ==================== USER_CORRECTION（入口钩子调用） ====================

    /**
     * 用户消息正则启发：命中启发词才落一条观察（payload 存消息头 + 客户端消息锚点，
     * 蒸馏阶段取全上下文）。客户端锚点可 null（渠道消息无前端 id）。
     */
    public void maybeRecordUserCorrection(String sessionId, String message, String clientUserMessageId,
                                          String clientAssistantId) {
        if (store == null || sessionId == null || message == null) {
            return;
        }
        try {
            if (!CORRECTION_HINT.matcher(message).find()) {
                return;
            }
            JSONObject payload = new JSONObject();
            payload.put("messageHead", head(message, 300));
            if (clientUserMessageId != null) {
                payload.put("userMessageId", clientUserMessageId);
            }
            if (clientAssistantId != null) {
                payload.put("prevAssistantId", clientAssistantId);
            }
            store.record(sessionId, LessonObservationStore.KIND_USER_CORRECTION, null, null,
                    payload.toJSONString());
        } catch (Exception e) {
            log.warn("用户纠正观察记录失败（不影响对话）: session={} error={}", sessionId, e.getMessage());
        }
    }

    // ==================== TOOL_ERROR / TEST_SIGNAL（装饰器调用） ====================

    /**
     * 工具执行结果观察（{@link ToolErrorObserver} 每次执行后调用）：
     * 报错落 TOOL_ERROR、红信号落 TEST_SIGNAL、成功触发配对。
     */
    private void observe(String sessionId, ToolExecutionRequest request, boolean error, String resultText) {
        if (store == null || sessionId == null || request == null) {
            return;
        }
        try {
            String tool = request.name() == null ? "" : request.name();
            String sig = signatureOf(tool, request.arguments());
            String text = resultText == null ? "" : resultText;
            if (error || text.contains(McpToolGuard.TIMEOUT_MARKER)) {
                JSONObject payload = new JSONObject();
                payload.put("category", classifyError(text));
                payload.put("errorHead", head(text, 300));
                payload.put("argsHead", head(request.arguments(), 200));
                store.record(sessionId, LessonObservationStore.KIND_TOOL_ERROR, tool, sig,
                        payload.toJSONString());
                markPending(sessionId, sig);
                return;
            }
            if (RED_TEST_SIGNAL.matcher(text).find()) {
                JSONObject payload = new JSONObject();
                payload.put("red", true);
                payload.put("head", head(text, 300));
                store.record(sessionId, LessonObservationStore.KIND_TEST_SIGNAL, tool, sig,
                        payload.toJSONString());
                markPending(sessionId, sig);
                return;
            }
            if (pendingPair.remove(pairKey(sessionId, sig))) {
                store.markResolved(sessionId, sig);
            }
        } catch (Exception e) {
            log.warn("教训观察记录失败（不影响执行）: tool={} error={}", request.name(), e.getMessage());
        }
    }

    private void markPending(String sessionId, String sig) {
        if (pendingPair.size() < MAX_PENDING_PAIRS) {
            pendingPair.add(pairKey(sessionId, sig));
        }
    }

    private static String pairKey(String sessionId, String sig) {
        return sessionId + "\u0000" + sig;
    }

    /**
     * 配对签名：口径与 {@link ToolRepetitionGuard} 的内部签名完全一致
     * （executeCommand 命令族归一，其余 JSON 归一）——复用其包内可见静态方法。
     */
    static String signatureOf(String toolName, String args) {
        String name = toolName == null ? "" : toolName;
        if ("executeCommand".equals(name)) {
            return name + "\u0000" + ToolRepetitionGuard.commandFamily(args);
        }
        return name + "\u0000" + ToolRepetitionGuard.normalizeArgs(args);
    }

    /** 错误类别（启发式分类：超时/文件不存在/权限/其他——蒸馏时的归并维度）。 */
    static String classifyError(String text) {
        if (text != null && text.contains(McpToolGuard.TIMEOUT_MARKER)) {
            return "TIMEOUT";
        }
        String s = text == null ? "" : text;
        if (s.contains("FileNotFoundException") || s.contains("No such file")
                || s.contains("系统找不到") || s.contains("Cannot find") || s.contains("不存在")) {
            return "FILE_NOT_FOUND";
        }
        if (s.contains("Permission denied") || s.contains("Access denied") || s.contains("拒绝访问")) {
            return "PERMISSION";
        }
        return "OTHER";
    }

    private static String head(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static String sessionIdOf(Object memoryId) {
        if (memoryId == null) {
            return null;
        }
        return memoryId instanceof String s ? s : String.valueOf(memoryId);
    }

    // ==================== 装饰器（装饰链最外层） ====================

    /**
     * 包装入口：recorder 为 null（测试/观察关闭）时原样返回内层，零开销；
     * 否则包一层 {@link ToolErrorObserver} 在 {@link ToolRepetitionGuard} 外侧
     * （观察在最外层：连熔断拦截的结构化错误文本也会被观察——那是模型反复撞同一堵墙的强信号）。
     */
    public static ToolExecutor observe(LessonObservationRecorder recorder, ToolExecutor inner) {
        return recorder == null ? inner : new ToolErrorObserver(recorder, inner);
    }

    /**
     * 工具错误观察装饰器：结果/异常观察后原样透传（不改写、不吞、不拦截）。
     * 与 {@link ToolRepetitionGuard}/{@link ToolCallStatsExecutor} 的差异：那两位会
     * 改变行为（拦截/统计），本类纯旁路观察。
     */
    public static final class ToolErrorObserver implements ToolExecutor {

        private final LessonObservationRecorder recorder;
        private final ToolExecutor delegate;

        public ToolErrorObserver(LessonObservationRecorder recorder, ToolExecutor delegate) {
            this.recorder = recorder;
            this.delegate = delegate;
        }

        @Override
        public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
            Object memoryId = context == null ? null : context.chatMemoryId();
            try {
                ToolExecutionResult result = delegate.executeWithContext(request, context);
                recorder.observe(sessionIdOf(memoryId), request, result.isError(), result.resultText());
                return result;
            } catch (Exception e) {
                recorder.observe(sessionIdOf(memoryId), request, true, e.toString());
                throw e;
            }
        }

        @Override
        public String execute(ToolExecutionRequest request, Object memoryId) {
            try {
                String result = delegate.execute(request, memoryId);
                recorder.observe(sessionIdOf(memoryId), request, false, result);
                return result;
            } catch (Exception e) {
                recorder.observe(sessionIdOf(memoryId), request, true, e.toString());
                throw e;
            }
        }
    }
}
