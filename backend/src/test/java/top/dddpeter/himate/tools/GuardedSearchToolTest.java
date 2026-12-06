package top.dddpeter.himate.tools;

import dev.langchain4j.web.search.WebSearchTool;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 搜索预算门面：used/maxSearches 进度访问器与超限短路。 */
class GuardedSearchToolTest {

    private GuardedSearchTool tool(WebSearchTool delegate) {
        return new GuardedSearchTool(delegate, () -> 8, () -> null);
    }

    @Test
    void usedTracksPerSessionAndClears() {
        WebSearchTool delegate = mock(WebSearchTool.class);
        when(delegate.searchWeb(org.mockito.ArgumentMatchers.anyString())).thenReturn("r");
        GuardedSearchTool tool = tool(delegate);

        assertEquals(0, tool.used("s1"));
        assertEquals(8, tool.maxSearches());
        tool.webSearch("q1", "s1");
        tool.webSearch("q2", "s1");
        assertEquals(2, tool.used("s1"));
        assertEquals(0, tool.used("s2"), "会话间隔离");

        tool.clearSession("s1");
        assertEquals(0, tool.used("s1"));
    }

    @Test
    void overBudgetShortCircuitsWithoutCallingDelegate() {
        WebSearchTool delegate = mock(WebSearchTool.class);
        when(delegate.searchWeb(org.mockito.ArgumentMatchers.anyString())).thenReturn("r");
        GuardedSearchTool tool = new GuardedSearchTool(delegate, () -> 1, () -> null);

        tool.webSearch("a", "s1");
        String second = tool.webSearch("b", "s1");

        assertTrue(second.contains("已达上限"), "超限应返回系统提示");
        verify(delegate, times(1)).searchWeb(org.mockito.ArgumentMatchers.anyString());
        assertEquals(2, tool.used("s1"), "超限调用也计数");
    }
}
