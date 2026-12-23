package top.dddpeter.himate.llm;

import java.util.List;
import java.util.Map;

/**
 * 上游响应归因头的线程通道（PLAN-SUBAGENT-MVP P1-2）：HTTP 层在 onOpen / 同步 execute
 * 截获 {@code trace-id} / {@code request-id}，同线程的 {@link LlmCallLogListener}
 * onResponse/onError 读走落库。读走即清，防线程池残留串到无关调用。
 *
 * <p>头名回退顺序参考 dsh：trace 取 x-ds-trace-id → x-trace-id → trace-id；
 * request 取 x-ds-request-id → x-request-id → request-id → x-deepseek-request-id。
 */
public final class LlmResponseHeaders {

    private static final String[] TRACE_HEADERS = {"x-ds-trace-id", "x-trace-id", "trace-id"};
    private static final String[] REQUEST_HEADERS = {"x-ds-request-id", "x-request-id",
            "request-id", "x-deepseek-request-id"};

    /** [traceId, requestId]，任一可 null。 */
    private static final ThreadLocal<String[]> CURRENT = new ThreadLocal<>();

    private LlmResponseHeaders() {
    }

    /** HTTP 层入口：从响应头提取归因对（大小写不敏感）。 */
    public static void capture(Map<String, List<String>> headers) {
        publish(extract(headers));
    }

    /** 提取归因对（不落 ThreadLocal；供流式路径先存实例字段、回调线程再发布）。 */
    public static String[] extract(Map<String, List<String>> headers) {
        if (headers == null || headers.isEmpty()) {
            return null;
        }
        String trace = first(headers, TRACE_HEADERS);
        String request = first(headers, REQUEST_HEADERS);
        return trace != null || request != null ? new String[]{trace, request} : null;
    }

    /**
     * 发布归因对到当前线程（流式路径用）：onOpen 跑在 sendAsync 完成线程上，与 SSE 事件
     * 回调线程（也是 ChatModelListener 回调线程）不同——onOpen 只能先存实例字段，
     * 首个事件/终态回调时在本线程发布，onResponse/onError 同链同步执行读得到。
     */
    public static void publish(String[] pair) {
        if (pair != null) {
            CURRENT.set(pair);
        }
    }

    /** 监听器出口：读走即清；无捕获返回 null。 */
    public static String[] take() {
        String[] v = CURRENT.get();
        CURRENT.remove();
        return v;
    }

    private static String first(Map<String, List<String>> headers, String[] names) {
        for (String n : names) {
            for (Map.Entry<String, List<String>> e : headers.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase(n)
                        && e.getValue() != null && !e.getValue().isEmpty()) {
                    String v = e.getValue().get(0);
                    if (v != null && !v.isBlank()) {
                        return v.trim();
                    }
                }
            }
        }
        return null;
    }
}
