package top.dddpeter.himate.llm;

import dev.langchain4j.service.tool.ToolArgumentsErrorHandler;
import dev.langchain4j.service.tool.ToolErrorContext;
import dev.langchain4j.service.tool.ToolErrorHandlerResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 工具参数错误处理：模型吐出语法非法的 JSON 参数时，转成带纠正指引的工具回执喂回模型，
 * 而不是让异常穿透打倒整回合。
 *
 * <p>背景（2026-12-26 实证，sessionId=1798241011323-ccnw6o）：模型输出
 * {@code Unexpected character ('r'): was expecting comma to separate Object entries}，
 * 崩在框架内部 {@code DefaultToolExecutor.prepareArguments → argumentsAsMap}。
 * 框架把这类异常包成 {@link dev.langchain4j.exception.ToolArgumentsException} 并分流到
 * <b>参数错误通道</b>（{@code ToolArgumentsErrorHandler}），与执行错误通道
 * （{@code ToolExecutionErrorHandler}，本项目已配 {@link UserStopPropagatingErrorHandler}）
 * 是两个独立扩展点。参数通道此前未配置，走框架默认实现——默认实现是<b>直接重抛</b>，
 * 于是整回合被收口成 UPSTREAM_FAIL，用户看到「上游模型服务异常」而模型服务其实是好的。
 *
 * <p>本 handler 只做一件事：把参数解析失败转成 {@code isError=true} 的回执。模型拿到
 * 回执后下一轮自行纠正参数，agent 循环继续。回执带 Jackson 原始报错（含列号）供模型定位，
 * 不带参数原文（无泄露面，且原文本身就是坏 JSON 对模型无帮助）。
 *
 * <p>用户停止必须穿透：与 {@link UserStopPropagatingErrorHandler} 同口径。参数阶段理论上
 * 不会出停止信号，但 {@code ToolTimeoutExecutor} 的线程池被中断时可能出取消类异常，
 * 不能被吞成回执让循环继续跑。
 */
public final class ToolArgumentsRecoveryHandler implements ToolArgumentsErrorHandler {

    private static final Logger log = LoggerFactory.getLogger(ToolArgumentsRecoveryHandler.class);

    /** 共享实例（无状态，可跨 assistant 复用）。 */
    public static final ToolArgumentsRecoveryHandler INSTANCE = new ToolArgumentsRecoveryHandler();

    private ToolArgumentsRecoveryHandler() {
    }

    @Override
    public ToolErrorHandlerResult handle(Throwable error, ToolErrorContext context) {
        String toolName = context == null || context.toolExecutionRequest() == null
                ? null : context.toolExecutionRequest().name();
        if (UserStopPropagatingErrorHandler.isUserStop(error)) {
            log.debug("工具参数阶段收到用户停止信号，异常上穿终止 agent 循环: tool={}", toolName);
            if (error instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException(error);
        }
        String reason = rootMessage(error);
        log.warn("工具 [{}] 参数不是合法 JSON，已转成回执让模型纠正: {}", toolName, reason);
        return ToolErrorHandlerResult.text(guidance(toolName, reason));
    }

    /** 纠正指引：讲清哪里错 + 怎么改，不把模型晾在原地。 */
    static String guidance(String toolName, String reason) {
        return "【工具参数格式错误】工具「" + (toolName == null ? "?" : toolName) + "」的参数不是合法 JSON（"
                + reason + "）。请重新给出完整、合法的 JSON 对象参数：字段之间用逗号分隔，"
                + "字符串值内的双引号要转义为 \\\"，不要使用单引号或尾逗号。不要原样重发。";
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        int depth = 0;
        while (t.getCause() != null && t.getCause() != t && depth++ < 10) {
            t = t.getCause();
        }
        String message = t.getMessage();
        if (message == null || message.isBlank()) {
            return t.getClass().getSimpleName();
        }
        // Jackson 报错带多行 Location（含 REDACTED 源提示），只保留首行特征即可
        int nl = message.indexOf('\n');
        return nl > 0 ? message.substring(0, nl).strip() : message.strip();
    }
}
