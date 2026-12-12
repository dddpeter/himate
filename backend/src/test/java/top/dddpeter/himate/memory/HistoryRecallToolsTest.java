package top.dddpeter.himate.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.db.DbConfig;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * recallHistory 回溯工具：关键词命中工具输出原文、多关键词排序、留空列举、
 * 无检查点/无命中话术、输出上限、会话隔离。
 */
class HistoryRecallToolsTest {

    @TempDir
    Path tempDir;

    private MemoryCheckpointStore store;
    private HistoryRecallTools tools;

    @BeforeEach
    void setUp() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        store = new MemoryCheckpointStore(jdbc, new DataSourceTransactionManager(ds), new ObjectMapper());
        tools = new HistoryRecallTools(store);
    }

    private void archive(String sessionId, String summary, ChatMessage... msgs) {
        store.save(sessionId, MemoryCheckpointStore.KIND_COMPACT, List.of(msgs), 100, summary);
    }

    @Test
    void 关键词命中工具输出原文() {
        ToolExecutionRequest req = ToolExecutionRequest.builder().id("t1").name("executeCommand")
                .arguments("{\"command\":\"git log\"}").build();
        archive("s1", "评审了今天的提交",
                AiMessage.from(List.of(req)),
                ToolExecutionResultMessage.from("t1", "executeCommand",
                        "exitCode: 1\n此时不应有 <<\nheredoc 未闭合"));

        String out = tools.recallHistory("heredoc", "s1");

        assertTrue(out.contains("检查点 #1"), out);
        assertTrue(out.contains("第 2 条"), out);
        assertTrue(out.contains("工具结果 executeCommand"), out);
        assertTrue(out.contains("heredoc 未闭合"), out);
        assertTrue(out.contains("命中 1 个关键词"), out);
    }

    @Test
    void 命中关键词多的消息排在前面() {
        archive("s1", "s",
                UserMessage.from("alpha only"),
                UserMessage.from("alpha and beta together"),
                UserMessage.from("beta only"));

        String out = tools.recallHistory("ALPHA, beta", "s1");

        int first = out.indexOf("【检查点");
        int second = out.indexOf("【检查点", first + 1);
        String firstBlock = out.substring(first, second);
        assertTrue(firstBlock.contains("alpha and beta together"), out);
        assertTrue(firstBlock.contains("命中 2 个关键词"), out);
    }

    @Test
    void 超长命中完整返回整条消息不截断() {
        // 不再按 chars 估算截断——半截内容（base64/JSON/代码块）是错误封装
        archive("s1", "s", UserMessage.from("前".repeat(5_000) + "needle-here" + "后".repeat(5_000)));

        String out = tools.recallHistory("needle", "s1");

        assertTrue(out.contains("needle-here"), out);
        // 完整原文应该能在输出里找到首尾各一段
        assertTrue(out.contains("前".repeat(50)), "应返回完整消息而非片段截断: " + out);
        assertTrue(out.contains("后".repeat(50)), "应返回完整消息而非片段截断: " + out);
    }

    @Test
    void 留空关键词时列出检查点与摘要() {
        archive("s1", "第一段摘要内容", UserMessage.from("a"));
        store.save("s1", MemoryCheckpointStore.KIND_HARD_TRIM, List.of(UserMessage.from("b")), 10, null);

        String out = tools.recallHistory("  ", "s1");

        assertTrue(out.contains("2 个归档检查点"), out);
        assertTrue(out.contains("#1"), out);
        assertTrue(out.contains("第一段摘要内容"), out);
        assertTrue(out.contains("无摘要"), out);
    }

    @Test
    void 没有检查点时明确提示() {
        assertTrue(tools.recallHistory("x", "s-none").contains("没有归档的检查点"));
    }

    @Test
    void 无命中时提示换关键词() {
        archive("s1", "s", UserMessage.from("hello world"));
        assertTrue(tools.recallHistory("nothing-here", "s1").contains("没有找到"));
    }

    @Test
    void 检索结果按条数上限显示不溢出() {
        // 条数上限（MAX_HITS）而非 chars 估算：保证输出可控，不靠估算截半截
        List<ChatMessage> msgs = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            msgs.add(UserMessage.from("needle " + i + " " + "z".repeat(3_000)));
        }
        store.save("s1", MemoryCheckpointStore.KIND_COMPACT, msgs, 100, "s");

        String out = tools.recallHistory("needle", "s1");

        // 按条数显示前 MAX_HITS 条，不是按 chars 估算截断
        assertTrue(out.contains("命中 40 条"), out);
        assertTrue(out.contains("显示前 " + HistoryRecallTools.MAX_HITS + " 条完整消息"), out);
        assertTrue(out.contains("条未显示"), out);
    }

    @Test
    void 检索不跨会话() {
        archive("s1", "s", UserMessage.from("shared-secret of s1"));
        archive("s2", "s", UserMessage.from("shared-secret of s2"));

        String out = tools.recallHistory("shared-secret", "s2");

        assertTrue(out.contains("of s2"), out);
        assertFalse(out.contains("of s1"), out);
    }

    @Test
    void 无法确定会话时不检索() {
        assertTrue(tools.recallHistory("x", null).contains("无法确定当前会话"));
        assertTrue(tools.recallHistory("x", "../etc").contains("无法确定当前会话"));
    }

    @Test
    void 关键词解析去重限数并统一小写() {
        assertEquals(List.of("a", "b", "c"), HistoryRecallTools.parseKeywords(" A, a，b、 c "));
        assertEquals(8, HistoryRecallTools.parseKeywords("1 2 3 4 5 6 7 8 9 10").size());
        assertTrue(HistoryRecallTools.parseKeywords(null).isEmpty());
    }

    @Test
    void 扫描达到上限就停_更早的检查点留到下次() {
        // 检查点 #1（早）：有命中但比较长；#2（新）：无命中
        archive("s1", "摘要一", UserMessage.from("early-needle " + "a".repeat(2_500)));
        archive("s1", "摘要二", UserMessage.from("b".repeat(2_000)));

        tools.maxScanChars = 3_000;
        String limited = tools.recallHistory("early-needle", "s1");
        assertTrue(limited.contains("未检索"), limited);
        assertFalse(limited.contains("early-needle "), "超预算的检查点不该被扫描");

        tools.maxScanChars = top.dddpeter.himate.memory.HistoryRecallTools.MAX_SCAN_CHARS;
        assertTrue(tools.recallHistory("early-needle", "s1").contains("early-needle"));
    }
}
