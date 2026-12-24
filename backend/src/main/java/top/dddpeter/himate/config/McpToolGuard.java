package top.dddpeter.himate.config;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.dddpeter.himate.llm.UserStopPropagatingErrorHandler;

/**
 * MCP 工具失败守卫：包装 MCP 工具的真实 {@link ToolExecutor}，把失败改写成
 * 带行动指引的结构化错误，让模型在工具挂掉时知道「换路」而不是直接放弃。
 *
 * <p>为什么要包一层：langchain4j 的工具循环在工具报错后本就会把错误喂回模型再跑
 * 一轮（{@code ToolService.shouldReturnImmediately}：anyToolErrored → false），
 * 但喂回去的文本是裸异常（如 {@code Connection refused: /127.0.0.1:8081}）——
 * 没有行动指引，弱模型通常直接回复「工具不可用」结束回合。更隐蔽的是超时：
 * langchain4j-mcp 的超时走 {@code RESULT_TIMEOUT}，isError=false，模型看到的
 * 只是一句普通文本，根本不知道发生了失败。本守卫把两种情况统一改写为
 * isError=true 的中文指引：先试其他工具完成同一目标，没有替代再如实告知用户。
 *
 * <p>超时识别：{@link McpManager} 构建 {@code DefaultMcpClient} 时把
 * {@code toolExecutionTimeoutErrorMessage} 设为 {@link #TIMEOUT_MARKER}，
 * 守卫据此把超时结果改写为显式错误（框架默认超时文本无法稳定判别）。
 *
 * <p>接入点：{@link McpFirstToolProvider#provideTools} 对每个 MCP 工具
 * {@code toBuilder().toolExecutor(new McpToolGuard(...))} 重建。
 */
public class McpToolGuard implements ToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(McpToolGuard.class);

    /** McpManager 写进 DefaultMcpClient 的超时结果标记；普通业务文本不可能包含该 ASCII 串。 */
    public static final String TIMEOUT_MARKER = "HIMATE_MCP_TOOL_TIMEOUT";

    private final String toolName;
    private final ToolExecutor delegate;

    public McpToolGuard(String toolName, ToolExecutor delegate) {
        this.toolName = toolName;
        this.delegate = delegate;
    }

    @Override
    public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
        try {
            ToolExecutionResult result = delegate.executeWithContext(request, context);
            if (!result.isError() && result.resultText() != null && result.resultText().contains(TIMEOUT_MARKER)) {
                log.warn("MCP 工具 [{}] 调用超时，改写为显式错误", toolName);
                return failure("调用超时");
            }
            return result;
        } catch (Exception e) {
            // 用户停止必须穿透：本守卫的职责是把「工具失败」改写成换路指引，但停止不是失败
            // ——吞成回执会让 agent 循环继续跑（模型对着回执再组织一跳），停止语义彻底失效。
            if (UserStopPropagatingErrorHandler.isUserStop(e)) {
                throw e;
            }
            log.warn("MCP 工具 [{}] 执行失败: {}", toolName, e.toString());
            return failure(rootMessage(e));
        }
    }

    @Override
    public String execute(ToolExecutionRequest request, Object memoryId) {
        try {
            return delegate.execute(request, memoryId);
        } catch (Exception e) {
            // 同上：停止信号穿透，不参与失败改写
            if (UserStopPropagatingErrorHandler.isUserStop(e)) {
                throw e;
            }
            log.warn("MCP 工具 [{}] 执行失败: {}", toolName, e.toString());
            return failureText(rootMessage(e));
        }
    }

    private ToolExecutionResult failure(String reason) {
        return ToolExecutionResult.builder()
                .isError(true)
                .resultText(failureText(reason))
                .build();
    }

    private String failureText(String reason) {
        return failureGuidance(toolName, reason);
    }

    /** 失败改写为重试指引（评审 P1-2）：官方 SDK 传输路径的失败以 isError=true 裸文本
     * 返回而非抛出，guard 的 catch 改写不到——SDK 客户端在失败分支直接复用本方法，
     * 保证两条传输通道错误口径一致。包内可见，供同包 OfficialSdkMcpClient 调用。 */
    static String failureGuidance(String toolName, String reason) {
        return "【工具调用失败】MCP 工具「" + toolName + "」本次调用失败（原因：" + reason + "）。"
                + "该工具当前不可用，不代表任务本身失败。请按顺序换路："
                + "①检查参数是否可修正后重试一次；"
                + "②迅速改用其他工具（含内置工具）或命令达成同一目标；"
                + "③必要时自己写脚本获取；"
                + "④若所有办法都不奏效，停止尝试，向用户如实说明该部分暂不可用并直接收尾作答。"
                + "不要对同一工具原地反复重试。";
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        String message = t.getMessage();
        return message == null || message.isBlank() ? t.getClass().getSimpleName() : message;
    }
}
