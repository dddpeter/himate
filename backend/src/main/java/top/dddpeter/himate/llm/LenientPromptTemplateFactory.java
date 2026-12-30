package top.dddpeter.himate.llm;

import dev.langchain4j.spi.prompt.PromptTemplateFactory;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 宽松提示词模板工厂（经 SPI 覆盖 langchain4j 默认实现）。
 *
 * <p>默认实现（{@code DefaultPromptTemplateFactory}）要求模板里每个 {@code {{xxx}}} 占位符
 * 都必须在变量表中存在，否则抛 {@code IllegalArgumentException: Value for the variable ... is missing}。
 * 而本项目所有 {@code @UserMessage String} 方法的入参本身就是模板——用户消息被原样拿去渲染，
 * 于是消息里任何字面量花括号（Go template {@code {{.data.token}}}、k8s jsonpath、
 * Vue/Handlebars/Jinja 片段……）都被当成缺失变量，整个回合必失败且重试无效。
 *
 * <p>本实现只替换「变量表里有非 null 值」的占位符，其余原样保留。对系统提示词无副作用：
 * {@code {{doc}}} 等由参数注入的变量照常替换。
 *
 * <p>取舍：变量名写错时不再报错，而是把 {@code {{typo}}} 原样发给模型。相比「一个花括号
 * 就让整轮对话报废」，这个方向更安全；拼错的模板在调试期能直接从模型回显里看出来。
 */
public final class LenientPromptTemplateFactory implements PromptTemplateFactory {

    @Override
    public Template create(Input input) {
        return new LenientTemplate(input.getTemplate());
    }

    /** 模板渲染：有值替换、无值保留原文。每次 render 新建 Matcher，无共享状态。 */
    static final class LenientTemplate implements Template {

        /** 与 langchain4j 默认实现同口径：{@code {{name}}} 与 {@code {{ name }}} 都算占位符。 */
        private static final Pattern VARIABLE_PATTERN = Pattern.compile("\\{\\{\\s*(.+?)\\s*\\}\\}");

        private final String template;

        LenientTemplate(String template) {
            this.template = template == null ? "" : template;
        }

        @Override
        public String render(Map<String, Object> variables) {
            // 无占位符直接返回，避免为空消息白建 Matcher
            if (!template.contains("{{")) {
                return template;
            }
            Matcher matcher = VARIABLE_PATTERN.matcher(template);
            StringBuilder out = new StringBuilder(template.length() + 64);
            while (matcher.find()) {
                String variable = matcher.group(1).trim();
                Object value = variables == null ? null : variables.get(variable);
                // 缺变量时保留原始写法（group(0) 含原空格），用户粘贴的模板片段原样进提示词
                String replacement = value == null ? matcher.group(0) : value.toString();
                matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
            }
            matcher.appendTail(out);
            return out.toString();
        }
    }
}
