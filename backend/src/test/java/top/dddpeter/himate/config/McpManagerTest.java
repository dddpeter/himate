package top.dddpeter.himate.config;

import org.junit.jupiter.api.Test;

import java.net.ConnectException;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** McpManager 错误摘要：界面指示器只需要可读原因，不要整串包装异常。 */
class McpManagerTest {

    @Test
    void 错误摘要取最内层原因() {
        Exception wrapped = new ExecutionException(new ConnectException("Connection refused"));
        assertEquals("ConnectException: Connection refused", McpManager.describe(wrapped));
    }

    @Test
    void 无消息时退回异常类型() {
        assertEquals("IllegalStateException", McpManager.describe(new IllegalStateException()));
        assertEquals("未知错误", McpManager.describe(null));
    }
}