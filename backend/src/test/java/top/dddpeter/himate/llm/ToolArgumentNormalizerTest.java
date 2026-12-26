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

    // ==================== 语法修复 ====================

    @Test
    void 尾逗号被修复() {
        assertEquals("{\"a\": 1}", ToolArgumentNormalizer.normalizeArguments("{\"a\": 1,}"));
        assertEquals("{\"a\": [1, 2]}", ToolArgumentNormalizer.normalizeArguments("{\"a\": [1, 2,],}"));
    }

    @Test
    void 单引号被修复() {
        assertEquals("{\"a\": \"hi\"}", ToolArgumentNormalizer.normalizeArguments("{'a': 'hi'}"));
    }

    @Test
    void 串内含双引号时不做单引号转换() {
        // 内容里的撇号是真实语义，不能被改写
        String apostrophe = "{\"a\": \"it's\", 'b': 1}";
        assertSame(apostrophe, ToolArgumentNormalizer.normalizeArguments(apostrophe),
                "修不好必须原样返回，不能造出语义不同的参数");
    }

    @Test
    void 缺逗号不补() {
        // 补在哪有歧义：{"a": 1 "b": 2} 可能是缺逗号也可能是键名写错
        String missing = "{\"a\": 1 \"b\": 2}";
        assertSame(missing, ToolArgumentNormalizer.normalizeArguments(missing));
    }

    @Test
    void 修复后仍非法则原样返回() {
        String garbage = "{not json at all";
        assertSame(garbage, ToolArgumentNormalizer.normalizeArguments(garbage));
    }

    @Test
    void 字符串值内部的逗号右括号不被误伤() {
        // 内容里的 ,} 是真实语义（代码片段/正则），只有顶层末尾的尾逗号才可修
        String content = "{\"code\": \"if (x) {a,}\"}";
        assertSame(content, ToolArgumentNormalizer.normalizeArguments(content),
                "合法参数里的 ,} 不能被当尾逗号吃掉");
    }

    @Test
    void 嵌套对象末尾的尾逗号被修复() {
        assertEquals("{\"a\": {\"b\": 1}}", ToolArgumentNormalizer.normalizeArguments("{\"a\": {\"b\": 1,}}"));
    }

    @Test
    void 多层嵌套的尾逗号一次全部修掉() {
        // 相邻两层都是尾逗号；逗号与右括号之间允许空白
        assertEquals("{\"a\": [[1, 2], {\"b\": []}]}",
                ToolArgumentNormalizer.normalizeArguments("{\"a\": [[1, 2,], {\"b\": [,]}]}"));
        // 逗号与右括号之间允许空白；只删逗号，空白原样保留（不做无关的格式改写）
        assertEquals("{\"a\": [1, 2 \n ]}",
                ToolArgumentNormalizer.normalizeArguments("{\"a\": [1, 2 ,\n ]}"));
    }

    @Test
    void 嵌套层里字符串内的逗号右括号不被误伤() {
        // 合法参数：字符串内容里的 ,} 与转义引号后的 ,] 都是真实内容
        String content = "{\"code\": \"a,}\", \"re\": \"x\\\", ]\"}";
        assertSame(content, ToolArgumentNormalizer.normalizeArguments(content),
                "合法参数里任意深度的 ,} ,] 都不能被当尾逗号吃掉");
        // 非法参数（嵌套层有尾逗号）且字符串里也有 ,}：只删字符串外的那一个
        assertEquals("{\"code\": \"a,}\", \"list\": [1]}",
                ToolArgumentNormalizer.normalizeArguments("{\"code\": \"a,}\", \"list\": [1,],}"));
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
