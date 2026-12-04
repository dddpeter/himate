package top.dddpeter.himate.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * ModelCatalogParser 单测：各家网关字段别名探测与「拿不到就返回 null」的保守语义。
 */
class ModelCatalogParserTest {

    private static com.fasterxml.jackson.databind.JsonNode json(String raw) throws Exception {
        return new ObjectMapper().readTree(raw);
    }

    @Test
    void 读context_length() throws Exception {
        assertEquals(128000L, ModelCatalogParser.contextWindow(
                json("{\"id\":\"m\",\"context_length\":128000}")));
    }

    @Test
    void 读context_window() throws Exception {
        assertEquals(200000L, ModelCatalogParser.contextWindow(
                json("{\"id\":\"m\",\"context_window\":200000}")));
    }

    @Test
    void 读max_input_tokens与max_context_length() throws Exception {
        assertEquals(96000L, ModelCatalogParser.contextWindow(
                json("{\"id\":\"m\",\"max_input_tokens\":96000}")));
        assertEquals(1000000L, ModelCatalogParser.contextWindow(
                json("{\"id\":\"m\",\"max_context_length\":1000000}")));
    }

    @Test
    void 优先取靠前别名() throws Exception {
        assertEquals(128000L, ModelCatalogParser.contextWindow(
                json("{\"context_length\":128000,\"context_window\":200000}")), "按优先级取第一个有效值");
    }

    @Test
    void 只有id时返回null不猜测() throws Exception {
        assertNull(ModelCatalogParser.contextWindow(json("{\"id\":\"glm-5.3-flash\"}")));
        assertNull(ModelCatalogParser.maxOutputTokens(json("{\"id\":\"glm-5.3-flash\"}")));
    }

    @Test
    void 零值与负值不算有效() throws Exception {
        assertNull(ModelCatalogParser.contextWindow(json("{\"context_length\":0}")));
        assertNull(ModelCatalogParser.contextWindow(json("{\"context_length\":-1}")));
        assertNull(ModelCatalogParser.contextWindow(json("{\"context_length\":null}")));
    }

    @Test
    void 最大输出字段别名() throws Exception {
        assertEquals(8192L, ModelCatalogParser.maxOutputTokens(json("{\"max_output_tokens\":8192}")));
        assertEquals(4096L, ModelCatalogParser.maxOutputTokens(json("{\"max_tokens\":4096}")));
        assertEquals(16384L, ModelCatalogParser.maxOutputTokens(json("{\"max_completion_tokens\":16384}")));
    }

    @Test
    void 字符串数字也能解析() throws Exception {
        assertEquals(64000L, ModelCatalogParser.contextWindow(json("{\"context_length\":\"64000\"}")));
    }

    @Test
    void 空节点安全() {
        assertNull(ModelCatalogParser.contextWindow(null));
        assertNull(ModelCatalogParser.maxOutputTokens(null));
    }
}