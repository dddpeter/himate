package top.dddpeter.himate.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;

/**
 * 工具调用出站响应守卫（借鉴 pi 的两道机制，均只在「明显畸形」时出手，合法参数原样透传）：
 *
 * <p>① 工具名+参数垫片（prepareArguments 思路）：在框架解析/执行前归一化常见模型怪癖——
 * 幻觉工具名（write_file→writeFile，经 {@link HallucinatedToolRecovery#tryNormalizeName}）、
 * 整段参数被 markdown 代码围栏包裹、双重编码（arguments 是「内容为 JSON 对象的字符串」）。
 * 修正发生在工具执行与记忆落库之前，避免一整轮 wasted 在参数解析失败上。
 *
 * <p>② LENGTH 判废（failToolCallsFromTruncatedMessage 思路）：finishReason=LENGTH（token 截断）
 * 且响应携带工具调用 → 本批判废。截断响应里的工具参数可能「看起来合法但残缺」，执行了就是灾难；
 * 判废后截断文本照常展示，模型下一轮自行带完整参数重发。
 */
@Slf4j
public final class ToolArgumentNormalizer {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ToolArgumentNormalizer() {
    }

    /** 归一化单条工具调用的 arguments；无修正时返回原引用（调用方据此判「未改动」）。 */
    public static String normalizeArguments(String arguments) {
        if (arguments == null) {
            return null;
        }
        String current = arguments.strip();
        if (current.isEmpty()) {
            return arguments;
        }
        // ① markdown 代码围栏剥离（```json ... ```）
        if (current.startsWith("```")) {
            int firstNl = current.indexOf('\n');
            if (firstNl > 0 && current.endsWith("```")) {
                current = current.substring(firstNl + 1, current.length() - 3).strip();
            }
        }
        // ② 双重编码解包：整体是 JSON 字符串字面量且解出的内容本身以 { 或 [ 开头
        if (current.startsWith("\"")) {
            try {
                Object parsed = MAPPER.readValue(current, Object.class);
                if (parsed instanceof String inner) {
                    String innerTrimmed = inner.strip();
                    if (innerTrimmed.startsWith("{") || innerTrimmed.startsWith("[")) {
                        MAPPER.readTree(innerTrimmed); // 内层必须是合法 JSON 才解包
                        current = innerTrimmed;
                    }
                }
            } catch (Exception ignored) {
                // 不是字符串字面量或内层非 JSON：保持原样
            }
        }
        return current.equals(arguments) ? arguments : current;
    }

    /** 归一化响应内全部工具调用的工具名与参数（幻觉名经 {@link HallucinatedToolRecovery} 归一改写）；无修正时返回原引用。 */
    public static ChatResponse normalizeResponse(ChatResponse response) {
        AiMessage msg = response.aiMessage();
        if (msg == null || msg.toolExecutionRequests() == null || msg.toolExecutionRequests().isEmpty()) {
            return response;
        }
        List<ToolExecutionRequest> reqs = msg.toolExecutionRequests();
        List<ToolExecutionRequest> normalized = null;
        for (int i = 0; i < reqs.size(); i++) {
            ToolExecutionRequest req = reqs.get(i);
            String fixedArgs = normalizeArguments(req.arguments());
            String fixedName = HallucinatedToolRecovery.tryNormalizeName(req.name());
            if (fixedArgs == req.arguments() && fixedName == null) {
                continue;
            }
            if (normalized == null) {
                normalized = new ArrayList<>(reqs);
            }
            if (fixedName != null) {
                log.info("工具名垫片归一: '{}' → '{}'", req.name(), fixedName);
            }
            if (fixedArgs != req.arguments()) {
                log.info("工具参数垫片修正: tool={} {} 字符 → {} 字符",
                        fixedName != null ? fixedName : req.name(), req.arguments().length(), fixedArgs.length());
            }
            ToolExecutionRequest fixed = req;
            if (fixedName != null) {
                fixed = fixed.toBuilder().name(fixedName).build();
            }
            if (fixedArgs != req.arguments()) {
                fixed = fixed.toBuilder().arguments(fixedArgs).build();
            }
            normalized.set(i, fixed);
        }
        if (normalized == null) {
            return response;
        }
        AiMessage rebuilt = msg.toBuilder().toolExecutionRequests(normalized).build();
        return response.toBuilder().aiMessage(rebuilt).build();
    }

    /** 是否「token 截断且携带工具调用」——LENGTH 判废的判定条件（调用方据此丢弃缓冲的调用）。 */
    public static boolean isTruncatedWithToolCalls(ChatResponse response) {
        AiMessage msg = response.aiMessage();
        return response.finishReason() == FinishReason.LENGTH
                && msg != null && msg.toolExecutionRequests() != null && !msg.toolExecutionRequests().isEmpty();
    }

    /** 剥离响应里的全部工具调用（LENGTH 判废的执行半步），文本保留。 */
    public static ChatResponse stripToolCalls(ChatResponse response) {
        AiMessage msg = response.aiMessage();
        if (msg == null || msg.toolExecutionRequests() == null || msg.toolExecutionRequests().isEmpty()) {
            return response;
        }
        log.warn("响应被 token 截断（finishReason=LENGTH）且携带 {} 个工具调用——整批判废不执行，"
                + "截断文本照常展示，模型下轮自行重发完整参数", msg.toolExecutionRequests().size());
        AiMessage textOnly = msg.toBuilder().toolExecutionRequests(List.of()).build();
        return response.toBuilder().aiMessage(textOnly).build();
    }

    /**
     * LENGTH 判废：token 截断的响应携带工具调用 → 整批判废（工具不执行）。
     * 返回剥离工具调用后的响应；非截断/无工具调用时返回原引用。
     */
    public static ChatResponse guardTruncatedToolCalls(ChatResponse response) {
        return isTruncatedWithToolCalls(response) ? stripToolCalls(response) : response;
    }

    /** 组合：先归一化参数，再 LENGTH 判废（同步链路一步到位）。 */
    public static ChatResponse guard(ChatResponse response) {
        return guardTruncatedToolCalls(normalizeResponse(response));
    }
}
