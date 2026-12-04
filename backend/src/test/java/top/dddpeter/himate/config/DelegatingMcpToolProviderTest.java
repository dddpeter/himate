package top.dddpeter.himate.config;

import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * DelegatingMcpToolProvider 单测：无可用 provider 时返回空结果，有则透传（热重载语义）。
 */
class DelegatingMcpToolProviderTest {

    @Test
    void 没有可用provider时返回空结果() {
        McpManager manager = mock(McpManager.class);
        when(manager.provider()).thenReturn(null);
        DelegatingMcpToolProvider delegating = new DelegatingMcpToolProvider(manager);

        ToolProviderResult result = delegating.provideTools(mock(ToolProviderRequest.class));
        assertEquals(0, result.tools().size());
    }

    @Test
    void 有provider时透传给当前实例() {
        McpManager manager = mock(McpManager.class);
        ToolProvider current = mock(ToolProvider.class);
        ToolProviderRequest request = mock(ToolProviderRequest.class);
        ToolProviderResult expected = ToolProviderResult.builder().build();
        when(manager.provider()).thenReturn(current);
        when(current.provideTools(request)).thenReturn(expected);

        ToolProviderResult result = new DelegatingMcpToolProvider(manager).provideTools(request);
        assertSame(expected, result);
        verify(current).provideTools(request);
    }
}
