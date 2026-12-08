package top.dddpeter.himate.llm;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 工具调用出站守卫：参数垫片（围栏/双重编码）+ LENGTH 判废。借鉴 pi 两道机制。 */
class ToolArgumentNormalizerTest {

    // ==================== normalizeArguments ====================

    @Test
    void 围栏包裹的参数被剥离() {
        String fenced = "```json\n{\"path\": \"a.md\", \"content\": \"hi\"}\n```";
        String out = ToolArgumentNormalizer.normalizeArguments(fenced);
        assertEquals("{\"path\": \"a.md\", \"content\": \"hi\"}", out);
    }

    @Test
    void 双重编码被解包() {
        String doubleEncoded = "\"{\\\"path\\\": \\\"a.md\\\"}\"";
        String out = ToolArgumentNormalizer.normalizeArguments(doubleEncoded);
        assertEquals("{\"path\": \"a.md\"}", out);
    }

    @Test
    void 合法参数原样透传() {
        String ok = "{\"path\": \"a.md\"}";
        assertSame(ok, ToolArgumentNormalizer.normalizeArguments(ok), "无修正必须返回原引用（调用方据此跳过改写）");
    }

    @Test
    void null与空白原样返回() {
        assertNull(ToolArgumentNormalizer.normalizeArguments(null));
        assertEquals("  ", ToolArgumentNormalizer.normalizeArguments("  "));
    }

    @Test
    void 双引号但内层非JSON不解包() {
        String plain = "\"just a text value\"";
        assertSame(plain, ToolArgumentNormalizer.normalizeArguments(plain));
    }

    // ==================== normalizeResponse ====================

    private static ChatResponse responseOf(FinishReason finishReason, ToolExecutionRequest... reqs) {
        return ChatResponse.builder()
                .aiMessage(AiMessage.builder().text("text").toolExecutionRequests(List.of(reqs)).build())
                .finishReason(finishReason)
                .build();
    }

    @Test
    void 响应内参数批量归一() {
        ChatResponse resp = responseOf(FinishReason.STOP,
                ToolExecutionRequest.builder().id("1").name("writeFile")
                        .arguments("```json\n{\"path\": \"a\"}\n```").build(),
                ToolExecutionRequest.builder().id("2").name("readFile").arguments("{\"path\": \"b\"}").build());
        ChatResponse out = ToolArgumentNormalizer.normalizeResponse(resp);
        assertEquals("{\"path\": \"a\"}", out.aiMessage().toolExecutionRequests().get(0).arguments());
        assertEquals("{\"path\": \"b\"}", out.aiMessage().toolExecutionRequests().get(1).arguments());
    }

    @Test
    void 无需修正时响应原引用返回() {
        ChatResponse resp = responseOf(FinishReason.STOP,
                ToolExecutionRequest.builder().id("1").name("readFile").arguments("{}").build());
        assertSame(resp, ToolArgumentNormalizer.normalizeResponse(resp));
    }

    // ==================== 工具名垫片 ====================

    @Test
    void 幻觉工具名在响应内被归一() {
        HallucinatedToolRecovery.registerKnownNames(Set.of("writeFile"));
        ChatResponse resp = responseOf(FinishReason.STOP,
                ToolExecutionRequest.builder().id("1").name("write_file")
                        .arguments("{\"path\": \"a\"}").build());
        ChatResponse out = ToolArgumentNormalizer.normalizeResponse(resp);
        assertEquals("writeFile", out.aiMessage().toolExecutionRequests().get(0).name(), "名字必须改写为真实名");
        assertEquals("{\"path\": \"a\"}", out.aiMessage().toolExecutionRequests().get(0).arguments());
    }

    @Test
    void 合法工具名与臆造名原样透传() {
        ChatResponse resp = responseOf(FinishReason.STOP,
                ToolExecutionRequest.builder().id("1").name("zap_mystery_tool").arguments("{}").build());
        ChatResponse out = ToolArgumentNormalizer.normalizeResponse(resp);
        assertEquals("zap_mystery_tool", out.aiMessage().toolExecutionRequests().get(0).name());
    }

    // ==================== LENGTH 判废 ====================

    @Test
    void 截断响应携带工具调用被判废() {
        ChatResponse truncated = responseOf(FinishReason.LENGTH,
                ToolExecutionRequest.builder().id("1").name("writeFile")
                        .arguments("{\"path\": \"a\", \"content\": \"被截").build());
        assertTrue(ToolArgumentNormalizer.isTruncatedWithToolCalls(truncated));
        ChatResponse stripped = ToolArgumentNormalizer.stripToolCalls(truncated);
        assertTrue(stripped.aiMessage().toolExecutionRequests().isEmpty(), "工具调用必须清空");
        assertEquals("text", stripped.aiMessage().text(), "文本保留");
    }

    @Test
    void 正常结束或无工具调用不判废() {
        ChatResponse stopWithTools = responseOf(FinishReason.STOP,
                ToolExecutionRequest.builder().id("1").name("readFile").arguments("{}").build());
        ChatResponse lengthTextOnly = responseOf(FinishReason.LENGTH);
        assertFalse(ToolArgumentNormalizer.isTruncatedWithToolCalls(stopWithTools));
        assertFalse(ToolArgumentNormalizer.isTruncatedWithToolCalls(lengthTextOnly));
        assertSame(stopWithTools, ToolArgumentNormalizer.guardTruncatedToolCalls(stopWithTools));
        assertSame(lengthTextOnly, ToolArgumentNormalizer.guardTruncatedToolCalls(lengthTextOnly));
    }
}
