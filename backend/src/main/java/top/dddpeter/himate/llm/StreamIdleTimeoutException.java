package top.dddpeter.himate.llm;

/**
 * LLM 流式响应读空闲超时：响应头已到、流开始后超过阈值无任何事件（上游静默挂死）。
 *
 * <p>与「用户停止」严格区分：这是故障不是用户意图，终态走瞬态错误分流
 * （{@code UPSTREAM_TRANSIENT}，有产出则自动续跑），不走 {@code INTERRUPTED} 收口。
 *
 * <p>识别口径：{@code MessageSanitizer.isTransientError} 按类名后缀匹配，不做编译期耦合。
 */
public class StreamIdleTimeoutException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public StreamIdleTimeoutException(long idleMs) {
        super("LLM 流式响应 " + idleMs + "ms 无任何事件，判定上游挂死已掐断");
    }
}
