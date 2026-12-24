package top.dddpeter.himate.service;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import org.junit.jupiter.api.Test;
import top.dddpeter.himate.coupon.CouponTools;
import top.dddpeter.himate.cron.CronTools;
import top.dddpeter.himate.memory.HistoryRecallTools;
import top.dddpeter.himate.memory.MemoryTools;
import top.dddpeter.himate.memory.UserMemoryTools;
import top.dddpeter.himate.skills.SkillTools;
import top.dddpeter.himate.tools.DocumentTools;
import top.dddpeter.himate.tools.FileTools;
import top.dddpeter.himate.tools.GitTools;
import top.dddpeter.himate.tools.GuardedSearchTool;
import top.dddpeter.himate.tools.ImageTools;
import top.dddpeter.himate.tools.ShellTools;
import top.dddpeter.himate.tools.TodoTools;
import top.dddpeter.himate.web.WebFetchTools;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 工具挂载与提示词的绑定守护（借鉴 hqins-coworker「工具集与能力段 1:1」纪律）：
 *
 * <p>HiMateAssistant 的常量段是手写文本，AssistantRegistry 的 builtinToolsFor 是挂载清单，
 * 两边靠注释互相提醒，已发生过两次漂移（bf1b284 补 shell/file 声明；本测试上线时补 17 个漏声明）。
 * 本测试把「一致」变成机械断言：
 * <ol>
 *   <li>每条链路挂载的每个 @Tool 真实名必须出现在该链路的 system 提示词里（防「挂了没说」）；</li>
 *   <li>同步/流式两接口同名方法的 @SystemMessage 拼接必须一致（防双链路漂移）；</li>
 *   <li>builtinToolsFor 里新挂载的工具类必须同步进下面的清单（防绕过本测试）。</li>
 * </ol>
 * 挂载了但故意不向模型声明的工具，加进对应 EXEMPT 集合并写明原因。
 */
class PromptToolBindingTest {

    /** 与 AssistantRegistry.builtinToolsFor(CHAT) 对应的工具类。新增挂载必须同步这里并补提示词声明。 */
    private static final List<Class<?>> CHAT_TOOL_CLASSES = List.of(
            MemoryTools.class, SkillTools.class, UserMemoryTools.class, HistoryRecallTools.class,
            ShellTools.class, FileTools.class, GitTools.class, DocumentTools.class, ImageTools.class,
            TodoTools.class, WebFetchTools.class, CouponTools.class, CronTools.class);

    /** 与 AssistantRegistry.builtinToolsFor(RESEARCH) 对应（含搜索预算守卫，无 coupon/cron）。 */
    private static final List<Class<?>> RESEARCH_TOOL_CLASSES = List.of(
            GuardedSearchTool.class, MemoryTools.class, SkillTools.class, UserMemoryTools.class,
            HistoryRecallTools.class, ShellTools.class, FileTools.class, GitTools.class,
            DocumentTools.class, ImageTools.class, TodoTools.class, WebFetchTools.class);

    /** 故意不在 chat 提示词里声明的工具名（须写原因）。 */
    private static final Set<String> EXEMPT_CHAT = Set.of();

    /** 故意不在 research 提示词里声明的工具名（须写原因）。 */
    private static final Set<String> EXEMPT_RESEARCH = Set.of();

    @Test
    void chat链路每个挂载工具名都有提示词声明() {
        String prompt = systemPromptOf(HiMateAssistant.class, "chat");
        List<String> missing = toolNames(CHAT_TOOL_CLASSES).stream()
                .filter(name -> !EXEMPT_CHAT.contains(name))
                .filter(name -> !prompt.contains(name))
                .collect(Collectors.toList());
        if (!missing.isEmpty()) {
            fail("chat 提示词未声明已挂载工具（模型会低估能力/幻觉调用方式）：" + missing
                    + "。补 HiMateAssistant 声明，或加进 EXEMPT_CHAT 并写明原因。");
        }
    }

    @Test
    void research链路每个挂载工具名都有提示词声明() {
        String prompt = systemPromptOf(HiMateAssistant.class, "research");
        List<String> missing = toolNames(RESEARCH_TOOL_CLASSES).stream()
                .filter(name -> !EXEMPT_RESEARCH.contains(name))
                .filter(name -> !prompt.contains(name))
                .collect(Collectors.toList());
        if (!missing.isEmpty()) {
            fail("research 提示词未声明已挂载工具：" + missing
                    + "。补 research 段或 MEMORY_GUIDE 声明，或加进 EXEMPT_RESEARCH 并写明原因。");
        }
    }

    @Test
    void 同步流式chat提示词一致() {
        assertEquals(systemPromptOf(HiMateAssistant.class, "chat"),
                systemPromptOf(StreamingAssistant.class, "chat"),
                "同步/流式 chat 的 @SystemMessage 拼接必须一致，改提示词须两边同改");
    }

    @Test
    void 同步流式图片理解提示词一致() {
        assertEquals(systemPromptOf(HiMateAssistant.class, "chatWithImage"),
                systemPromptOf(StreamingAssistant.class, "chatWithImage"),
                "同步/流式 chatWithImage 的 @SystemMessage 拼接必须一致");
    }

    @Test
    void builtinToolsFor新挂载的工具类必须进入本测试清单() throws Exception {
        String source = Files.readString(Path.of(
                "src/main/java/top/dddpeter/himate/service/AssistantRegistry.java"));
        // 只扫 builtinToolsFor 方法体（别处 tools.add(tool) 是 MCP 合并 helper，与挂载清单无关）
        int fn = source.indexOf("builtinToolsFor(Family family)");
        int fnEnd = source.indexOf("\n    }", fn);
        assertTrue(fn > 0 && fnEnd > fn, "AssistantRegistry.java 里找不到 builtinToolsFor 方法体");
        String body = source.substring(fn, fnEnd);
        Set<String> mountedTypes = new LinkedHashSet<>();
        // tools.add(xxxTools)、addIfPresent(tools, xxxTools)、addSearchToolWithBudget(tools)（→ searchBudgetGuard）
        Pattern add = Pattern.compile(
                "tools\\.add\\((\\w+)\\)|addIfPresent\\(tools,\\s*(\\w+)\\)|addSearchToolWithBudget\\(tools\\)");
        Matcher m = add.matcher(body);
        Set<String> fields = new LinkedHashSet<>();
        while (m.find()) {
            String f = m.group(1) != null ? m.group(1) : (m.group(2) != null ? m.group(2) : "searchBudgetGuard");
            fields.add(f);
        }
        for (String field : fields) {
            Pattern decl = Pattern.compile("([\\w.]+)\\s+" + field + "\\s*[;=]");
            Matcher d = decl.matcher(source);
            if (d.find()) {
                String type = d.group(1);
                mountedTypes.add(type.substring(type.lastIndexOf('.') + 1));
            } else {
                fail("无法在 AssistantRegistry.java 里定位工具字段 " + field + " 的类型声明");
            }
        }
        Set<String> known = new LinkedHashSet<>();
        for (Class<?> c : CHAT_TOOL_CLASSES) {
            known.add(c.getSimpleName());
        }
        for (Class<?> c : RESEARCH_TOOL_CLASSES) {
            known.add(c.getSimpleName());
        }
        // McpFirstToolProvider 合并的 MCP 侧工具不在此清单管辖（动态来源）
        mountedTypes.removeIf(t -> t.equals("Object") || t.endsWith("Provider"));
        List<String> unknown = mountedTypes.stream()
                .filter(t -> !known.contains(t)).collect(Collectors.toList());
        if (!unknown.isEmpty()) {
            fail("builtinToolsFor 挂载了新工具类 " + unknown
                    + "：须把它加进 CHAT/RESEARCH_TOOL_CLASSES，并在对应提示词段补声明。");
        }
    }

    /** 反射读取 AiService 接口方法的 @SystemMessage 拼接结果（常量折叠后即最终文本）。 */
    private static String systemPromptOf(Class<?> aiService, String methodName) {
        Method method = null;
        for (Method m : aiService.getDeclaredMethods()) {
            if (m.getName().equals(methodName) && m.getParameterCount() >= 1) {
                method = m;
                break;
            }
        }
        if (method == null) {
            fail(aiService.getSimpleName() + " 里找不到方法 " + methodName);
        }
        dev.langchain4j.service.SystemMessage ann =
                method.getAnnotation(dev.langchain4j.service.SystemMessage.class);
        if (ann == null) {
            fail(aiService.getSimpleName() + "." + methodName + " 缺少 @SystemMessage");
        }
        return String.join("\n", ann.value());
    }

    /** 与运行时 builtinToolNames 同源：反射 @Tool 真实名（无 name 时取方法名）。 */
    private static List<String> toolNames(List<Class<?>> classes) {
        List<String> names = new ArrayList<>();
        for (Class<?> c : classes) {
            for (ToolSpecification spec : ToolSpecifications.toolSpecificationsFrom(c)) {
                names.add(spec.name());
            }
        }
        return names;
    }
}
