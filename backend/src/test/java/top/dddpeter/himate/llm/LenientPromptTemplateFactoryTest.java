package top.dddpeter.himate.llm;

import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.spi.ServiceHelper;
import dev.langchain4j.spi.prompt.PromptTemplateFactory;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 宽松模板工厂：用户消息里的字面量花括号不再让整轮对话失败。
 *
 * <p>回归背景（2026-12-30 生产日志）：用户粘贴 k8s 取 token 命令
 * {@code -o go-template='{{.data.token}}'}，`@UserMessage String` 把它当模板，
 * langchain4j 默认实现因缺变量 {@code .data.token} 抛 IllegalArgumentException，
 * 意图分类与主链路双双失败，同一消息重试 4 次全废。
 */
class LenientPromptTemplateFactoryTest {

    /** 缺失变量必须原样保留，而不是抛异常（本类要钉住的核心行为）。 */
    @Test
    void missingVariableKeptVerbatim() {
        String out = new LenientPromptTemplateFactory()
                .create(() -> "-o go-template='{{.data.token}}'").render(Map.of("message", "x"));
        assertEquals("-o go-template='{{.data.token}}'", out);
    }

    /** 有值变量照常替换：文档问答的 {{doc}} 不受影响。 */
    @Test
    void providedVariableStillReplaced() {
        String out = new LenientPromptTemplateFactory()
                .create(() -> "【文档内容】\n{{doc}}").render(Map.of("doc", "正文"));
        assertEquals("【文档内容】\n正文", out);
    }

    /** 混合场景：已提供变量替换、未提供变量保留，两者互不干扰。 */
    @Test
    void mixedVariablesHandledIndependently() {
        String tpl = "问题：{{message}}\n片段：{{ .data.token }}\n文档：{{doc}}";
        String out = new LenientPromptTemplateFactory().create(() -> tpl)
                .render(Map.of("message", "怎么取 token", "doc", "D"));
        assertEquals("问题：怎么取 token\n片段：{{ .data.token }}\n文档：D", out);
    }

    /** 无花括号的普通消息原样返回（绝大多数回合走这条路）。 */
    @Test
    void plainTextUntouched() {
        String plain = "帮我看看这段 Java 代码，花括号 { } 不影响。";
        assertEquals(plain, new LenientPromptTemplateFactory().create(() -> plain).render(Map.of()));
    }

    /** 值为 null 视为未提供，保留原文而不是渲染出 "null"。 */
    @Test
    void nullValueKeepsPlaceholder() {
        String out = new LenientPromptTemplateFactory()
                .create(() -> "A{{doc}}B").render(java.util.Collections.singletonMap("doc", null));
        assertEquals("A{{doc}}B", out);
    }

    /**
     * 端到端钉住 SPI 注册：{@link PromptTemplate} 的静态工厂必须加载到本类。
     * SPI 文件丢失/包名写错时，生产上会静默退回默认实现——这个用例专门防这种无声回退。
     */
    @Test
    void spiFactoryRegistered() {
        Collection<PromptTemplateFactory> factories = ServiceHelper.loadFactories(PromptTemplateFactory.class);
        assertTrue(factories.stream().anyMatch(f -> f instanceof LenientPromptTemplateFactory),
                "META-INF/services 未注册 LenientPromptTemplateFactory: " + factories);
        assertInstanceOf(LenientPromptTemplateFactory.class, factories.iterator().next());
    }

    /** 走 PromptTemplate 真实入口（即 {@code @UserMessage} 生效路径）：字面量花括号不再抛异常。 */
    @Test
    void promptTemplateApplyToleratesBraces() {
        String rendered = PromptTemplate.from("echo $(kubectl -o go-template='{{.data.token}}')")
                .apply(Map.of("message", "message", "sessionId", "sid"))
                .text();
        assertEquals("echo $(kubectl -o go-template='{{.data.token}}')", rendered);
    }
}
