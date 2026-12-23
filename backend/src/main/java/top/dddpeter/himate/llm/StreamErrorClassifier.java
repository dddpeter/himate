package top.dddpeter.himate.llm;

import java.util.Locale;

/**
 * 流式错误分类器（PLAN-SUBAGENT-MVP P1-1）：把上游异常映射为稳定分类码。
 *
 * <p>替代 {@link MessageSanitizer#isTransientError} 的「瞬态/非瞬态」二分，为重试策略、
 * 压缩触发、遥测统计提供细粒度口径。判定顺序即优先级：越具体的越先判。
 *
 * <p>分类码口径参考 dsh llm-deepseek 的稳定 code 集，只保留 HiMate 能可靠识别的子集。
 */
public final class StreamErrorClassifier {

    /** 稳定分类码。 */
    public enum Code {
        /** 401/403：凭证缺失或无权限，重试无意义。 */
        AUTH,
        /** 余额/配额耗尽，重试无意义。 */
        QUOTA,
        /** 429 限流，退避后可重试。 */
        RATE_LIMIT,
        /** 上下文超限，应触发压缩而非重试。 */
        CONTEXT_WINDOW_EXCEEDED,
        /** 消息参数非法（400 家族），修序列后可重试。 */
        INVALID_REQUEST,
        /** 上游 5xx。 */
        SERVER,
        /** 网络/超时类故障。 */
        TRANSPORT,
        /** 模型输出内容被安全策略拒绝，明确不重试。 */
        CONTENT_REFUSED,
        /** 模型返回空响应，可重试。 */
        EMPTY_RESPONSE,
        /** 工具参数非法（JSON 解析失败等），不重试。 */
        INVALID_TOOL_ARGUMENTS,
        /** 用户主动停止。 */
        ABORTED,
        /** 未归类。 */
        UNKNOWN
    }

    private StreamErrorClassifier() {
    }

    /** 分类入口：沿 cause 链找首个能识别的特征。 */
    public static Code classify(Throwable e) {
        Throwable t = e;
        int depth = 0;
        while (t != null && depth++ < 10) {
            Code hit = classifyOne(t);
            if (hit != null) {
                return hit;
            }
            if (t.getCause() == t) {
                break;
            }
            t = t.getCause();
        }
        return Code.UNKNOWN;
    }

    /** 是否值得重试：CONTENT_REFUSED / AUTH / QUOTA / INVALID_TOOL_ARGUMENTS 明确不重试。 */
    public static boolean retryable(Code code) {
        return code != Code.CONTENT_REFUSED && code != Code.AUTH
                && code != Code.QUOTA && code != Code.INVALID_TOOL_ARGUMENTS
                && code != Code.ABORTED;
    }

    private static Code classifyOne(Throwable t) {
        String name = t.getClass().getName();
        if (name.endsWith("UserStoppedException")) {
            return Code.ABORTED;
        }
        if (MessageSanitizer.isContextOverflow(t)) {
            return Code.CONTEXT_WINDOW_EXCEEDED;
        }
        String msg = t.getMessage();
        String m = msg == null ? "" : msg.toLowerCase(Locale.ROOT);
        if (m.isEmpty()) {
            return transportByName(name);
        }
        if (m.contains("401") || m.contains("invalid api key") || m.contains("authentication")
                || m.contains("unauthorized") || m.contains("403") || m.contains("permission")) {
            return Code.AUTH;
        }
        if (m.contains("insufficient quota") || m.contains("quota") || m.contains("balance")
                || m.contains("余额不足") || m.contains("402")) {
            return Code.QUOTA;
        }
        if (m.contains("429") || m.contains("rate limit") || m.contains("too many requests")) {
            return Code.RATE_LIMIT;
        }
        if (m.contains("content_filter") || m.contains("content policy") || m.contains("safety")
                || m.contains("敏感") || m.contains("refus")) {
            return Code.CONTENT_REFUSED;
        }
        if (m.contains("empty response") || m.contains("no choices") || m.contains("空响应")) {
            return Code.EMPTY_RESPONSE;
        }
        if (m.contains("tool") && (m.contains("argument") || m.contains("json"))
                && (m.contains("invalid") || m.contains("parse") || m.contains("expected"))) {
            return Code.INVALID_TOOL_ARGUMENTS;
        }
        if (MessageSanitizer.isMessageParamError(t)) {
            return Code.INVALID_REQUEST;
        }
        if (m.contains("\"code\":5") || m.contains("http 5") || m.contains("500")
                || m.contains("502") || m.contains("503") || m.contains("504")) {
            return Code.SERVER;
        }
        return transportByName(name);
    }

    private static Code transportByName(String name) {
        if (name.endsWith("TimeoutException") || name.endsWith("ConnectException")
                || name.endsWith("HttpTimeoutException") || name.endsWith("ClosedChannelException")
                || name.endsWith("SocketException") || name.endsWith("EOFException")) {
            return Code.TRANSPORT;
        }
        return null;
    }
}
