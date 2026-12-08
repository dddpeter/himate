package top.dddpeter.himate.llm;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 幻觉工具名纠偏：snake↔camel 归一提示 + 未知工具通用提示（不炸流，模型自纠）。 */
class HallucinatedToolRecoveryTest {

    private static final Set<String> KNOWN = Set.of("writeFile", "editFileBatch", "readFile", "grep", "browser_navigate");

    private static ToolExecutionRequest request(String name) {
        return ToolExecutionRequest.builder().id("call-1").name(name)
                .arguments("{\"path\": \"a.md\"}").build();
    }

    // ==================== 全局目录 + 出站归一判定 ====================

    @Test
    void 出站垫片归一判定从严() {
        HallucinatedToolRecovery.registerKnownNames(KNOWN);
        // 合法原名不动
        assertNull(HallucinatedToolRecovery.tryNormalizeName("writeFile"));
        // snake 幻觉名 → 驼峰真实名
        assertEquals("writeFile", HallucinatedToolRecovery.tryNormalizeName("write_file"));
        // 驼峰幻觉名 → snake 真实名（MCP 场景）
        assertEquals("browser_navigate", HallucinatedToolRecovery.tryNormalizeName("browserNavigate"));
        // 完全臆造名不动（归一后也不在目录）
        assertNull(HallucinatedToolRecovery.tryNormalizeName("zap_mystery_tool"));
        assertNull(HallucinatedToolRecovery.tryNormalizeName(null));
    }

    // ==================== snake→camel ====================

    @Test
    void snake误名纠正为驼峰真实名() {
        Function<ToolExecutionRequest, ToolExecutionResultMessage> strategy = HallucinatedToolRecovery.strategy(KNOWN);
        ToolExecutionResultMessage out = strategy.apply(request("write_file"));
        assertTrue(out.text().contains("'writeFile'"), "必须点名正确工具名: " + out.text());
        assertTrue(out.text().contains("重新发起"), "必须要求模型重发调用");
    }

    @Test
    void 多段下划线归一() {
        assertEquals("editFileBatch", HallucinatedToolRecovery.snakeToCamel("edit_file_batch"));
    }

    @Test
    void 无下划线归一返回null() {
        assertNull(HallucinatedToolRecovery.snakeToCamel("grep"));
        assertNull(HallucinatedToolRecovery.snakeToCamel(null));
    }

    // ==================== camel→snake ====================

    @Test
    void 驼峰误名纠正为snake真实名() {
        Function<ToolExecutionRequest, ToolExecutionResultMessage> strategy = HallucinatedToolRecovery.strategy(KNOWN);
        ToolExecutionResultMessage out = strategy.apply(request("browserNavigate"));
        assertTrue(out.text().contains("'browser_navigate'"), "必须点名正确工具名: " + out.text());
    }

    @Test
    void 无大写字母反向归一返回null() {
        assertNull(HallucinatedToolRecovery.camelToSnake("grep"));
        assertNull(HallucinatedToolRecovery.camelToSnake(null));
    }

    // ==================== 未知工具 ====================

    @Test
    void 完全臆造的工具名走通用提示() {
        Function<ToolExecutionRequest, ToolExecutionResultMessage> strategy = HallucinatedToolRecovery.strategy(KNOWN);
        ToolExecutionResultMessage out = strategy.apply(request("delete_all_users"));
        assertTrue(out.text().contains("不存在"), "通用提示必须说明工具不存在: " + out.text());
        assertFalse(out.text().contains("'deleteAllUsers'"), "不得向模型推荐不存在的工具名");
    }

    @Test
    void 纠偏结果消息id与请求一致() {
        ToolExecutionResultMessage out = HallucinatedToolRecovery.strategy(KNOWN).apply(request("write_file"));
        assertEquals("call-1", out.id(), "id 必须取自请求（框架按 id 配对工具结果与调用）");
    }
}
