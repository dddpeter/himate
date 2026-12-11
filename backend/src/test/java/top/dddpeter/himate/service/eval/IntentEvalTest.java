package top.dddpeter.himate.service.eval;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 意图分类离线评测（Hello-Agents 第 12 章：评测集门禁；PLAN-PRODUCTION P0-9）。
 *
 * <p>两层评测：
 * <ol>
 *   <li><b>解析层</b>：LlmOutputParser 对标注集模拟的 LLM 输出（含脏输出变体）
 *       的解析正确率——不依赖真实 LLM，可稳定回归；</li>
 *   <li><b>路由层</b>：给定解析结果，意图映射与 imagePrompt 校验的决策正确率。</li>
 * </ol>
 *
 * <p>标注集 20 条：4 类意图（chat/research/image/tts/ppt 共 5 组）× 4 条，
 * 覆盖易混淆样本（"图神经网络"非生图、"换个颜色"延续生图等）。
 * 端到端分类准确率（真实 LLM 参与）属于集成评测，需 HQAI 凭证环境单独跑，不入单元门禁。
 *
 * <p>输出：逐样本明细（输入/期望/实际/通过）打全量断言，失败信息含样本 id 便于归因。
 */
class IntentEvalTest {

    /** 单条标注样本：输入文本 + 模拟 LLM 输出变体 + 期望意图 + 期望 imagePrompt 非空。 */
    record Case(String id, String input, Map<String, String> llmOutputVariants,
                String expectedIntent, boolean expectImagePrompt) {}

    /** 标注集（4 类意图各 4 条；image 额外含延续上文样本）。 */
    private static final List<Case> CASES = List.of(
            // ---- chat ----
            new Case("chat-1", "图神经网络是什么", Map.of("clean", "{\"intent\":\"chat\",\"imagePrompt\":\"\"}"), "SIMPLE_CHAT", false),
            new Case("chat-2", "帮我写一首关于春天的诗", Map.of("fenced", "```json\n{\"intent\":\"chat\",\"imagePrompt\":\"\"}\n```"), "SIMPLE_CHAT", false),
            new Case("chat-3", "把这段话翻译成英文：今天天气不错", Map.of("chatty", "分类结果：{\"intent\":\"chat\",\"imagePrompt\":\"\"} 请查收"), "SIMPLE_CHAT", false),
            new Case("chat-4", "什么是量子纠缠？", Map.of("trailingComma", "{\"intent\":\"chat\",\"imagePrompt\":\"\",}"), "SIMPLE_CHAT", false),
            // 2026-12-11 事故原句：否定语境必须判 chat（曾被判 ppt，连生三份无关演示文稿）
            new Case("chat-5", "不要生成ppt，这是个思考文档，我想查问题", Map.of("clean", "{\"intent\":\"chat\",\"imagePrompt\":\"\",\"pptTopic\":\"\"}"), "SIMPLE_CHAT", false),
            // ---- research ----
            new Case("res-1", "调研一下 2026 年多模态大模型的发展", Map.of("clean", "{\"intent\":\"research\",\"imagePrompt\":\"\"}"), "RESEARCH", false),
            new Case("res-2", "帮我查一下 SearXNG 和 Google 的区别", Map.of("fenced", "```json\n{\"intent\":\"research\",\"imagePrompt\":\"\"}\n```"), "RESEARCH", false),
            new Case("res-3", "分析一下最近的 k8s 存储方案选型", Map.of("chatty", "好的。{\"intent\":\"research\",\"imagePrompt\":\"\"}"), "RESEARCH", false),
            new Case("res-4", "研究一下 RAG 的最新进展", Map.of("curlyQuotes", "{“intent”:“research”,“imagePrompt”:“”}"), "RESEARCH", false),
            // ---- image（含延续上文）----
            new Case("img-1", "画一张日落海滩", Map.of("clean", "{\"intent\":\"image\",\"imagePrompt\":\"金色夕阳下的海滩，海浪轻拍沙滩\"}"), "MEDIA_GENERATION", true),
            new Case("img-2", "帮我生成一张赛博朋克城市的图", Map.of("fenced", "```json\n{\"intent\":\"image\",\"imagePrompt\":\"赛博朋克风格的未来城市夜景\"}\n```"), "MEDIA_GENERATION", true),
            new Case("img-3", "再来一张", Map.of("clean", "{\"intent\":\"image\",\"imagePrompt\":\"与上一张同主题的另一构图\"}"), "MEDIA_GENERATION", true),
            new Case("img-4", "换个蓝色", Map.of("chatty", "{\"intent\":\"image\",\"imagePrompt\":\"同构图但主色调改为蓝色\"} 好的"), "MEDIA_GENERATION", true),
            // ---- tts ----
            new Case("tts-1", "把这段话读出来", Map.of("clean", "{\"intent\":\"tts\",\"imagePrompt\":\"\"}"), "MEDIA_GENERATION", false),
            new Case("tts-2", "帮我配音", Map.of("fenced", "```json\n{\"intent\":\"tts\",\"imagePrompt\":\"\"}\n```"), "MEDIA_GENERATION", false),
            new Case("tts-3", "转成语音", Map.of("trailingComma", "{\"intent\":\"tts\",\"imagePrompt\":\"\",}"), "MEDIA_GENERATION", false),
            new Case("tts-4", "念一遍这段文字", Map.of("curlyQuotes", "{“intent”:“tts”,“imagePrompt”:“”}"), "MEDIA_GENERATION", false),
            // ---- ppt ----
            new Case("ppt-1", "做一份关于AI趋势的ppt", Map.of("clean", "{\"intent\":\"ppt\",\"imagePrompt\":\"\"}"), "MEDIA_GENERATION", false),
            new Case("ppt-2", "生成一份演示文稿", Map.of("chatty", "{\"intent\":\"ppt\",\"imagePrompt\":\"\"} 已完成分类"), "MEDIA_GENERATION", false),
            new Case("ppt-3", "做个汇报材料的幻灯片", Map.of("fenced", "```json\n{\"intent\":\"ppt\",\"imagePrompt\":\"\"}\n```"), "MEDIA_GENERATION", false),
            new Case("ppt-4", "帮我出一份 deck", Map.of("trailingComma", "{\"intent\":\"ppt\",\"imagePrompt\":\"\",}"), "MEDIA_GENERATION", false),
            // 无 ppt 字样的语义请求：关键词表覆盖不到，只能靠语义判定（2026-12-11 语义化改造）
            new Case("ppt-5", "把刚才讨论的整理成十页、周一给客户讲的汇报",
                    Map.of("clean", "{\"intent\":\"ppt\",\"imagePrompt\":\"\",\"pptTopic\":\"面向客户的方案汇报\"}"),
                    "MEDIA_GENERATION", false)
    );

    private final top.dddpeter.himate.service.LlmOutputParser parser =
            new top.dddpeter.himate.service.LlmOutputParser();

    /** 解析结果 → 意图映射（与 HiMateService.classifyByLlm 同一决策逻辑）。 */
    private static String route(JSONObject j) {
        if (j == null) {
            return "PARSE_FAIL";
        }
        String intent = j.getString("intent");
        return switch (intent == null ? "chat" : intent) {
            case "image", "tts", "ppt" -> "MEDIA_GENERATION";
            case "research" -> "RESEARCH";
            default -> "SIMPLE_CHAT";
        };
    }

    @Test
    void 解析层_标注集全部脏输出变体可解析() {
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Case c : CASES) {
            for (var variant : c.llmOutputVariants().entrySet()) {
                total++;
                JSONObject j = parser.parseLlmJson(variant.getValue());
                if (j == null) {
                    failures.add(c.id() + "[" + variant.getKey() + "] 解析失败");
                    continue;
                }
                String routed = route(j);
                if (!c.expectedIntent().equals(routed)) {
                    failures.add(c.id() + "[" + variant.getKey() + "] 期望 " + c.expectedIntent()
                            + " 实际 " + routed + " 原始输出=" + variant.getValue());
                }
            }
        }
        assertTrue(failures.isEmpty(),
                "解析/路由失败 " + failures.size() + " 条:\n" + String.join("\n", failures));
        assertEquals(22, total, "标注集样本数应为 22");
    }

    @Test
    void 路由层_imagePrompt校验() {
        List<String> failures = new ArrayList<>();
        for (Case c : CASES) {
            String raw = c.llmOutputVariants().values().iterator().next();
            JSONObject j = parser.parseLlmJson(raw);
            if (j == null) {
                failures.add(c.id() + " 解析失败");
                continue;
            }
            String prompt = top.dddpeter.himate.service.LlmOutputParser.validString(j, "imagePrompt", 500);
            if (c.expectImagePrompt() && (prompt == null || prompt.isBlank())) {
                failures.add(c.id() + " 期望非空 imagePrompt，实际空");
            }
            if (!c.expectImagePrompt() && prompt != null && !prompt.isBlank()) {
                failures.add(c.id() + " 期望空 imagePrompt，实际=" + prompt);
            }
        }
        assertTrue(failures.isEmpty(), "imagePrompt 校验失败:\n" + String.join("\n", failures));
    }

    /** pptTopic 字段契约：仅 ppt 意图时取用，且空串/缺失统一归一为 null（handleMedia 走兜底提炼）。 */
    @Test
    void 路由层_pptTopic契约() {
        JSONObject withTopic = parser.parseLlmJson(
                "{\"intent\":\"ppt\",\"imagePrompt\":\"\",\"pptTopic\":\"AI 趋势概览\"}");
        assertEquals("AI 趋势概览", top.dddpeter.himate.service.LlmOutputParser.validString(withTopic, "pptTopic", 60));

        JSONObject emptyTopic = parser.parseLlmJson("{\"intent\":\"ppt\",\"imagePrompt\":\"\",\"pptTopic\":\"\"}");
        assertNull(top.dddpeter.himate.service.LlmOutputParser.validString(emptyTopic, "pptTopic", 60),
                "空主题视为缺失，由 handleMedia 回退到 extractPptTopic");

        JSONObject missingField = parser.parseLlmJson("{\"intent\":\"ppt\",\"imagePrompt\":\"\"}");
        assertNull(top.dddpeter.himate.service.LlmOutputParser.validString(missingField, "pptTopic", 60),
                "老格式输出也不能炸");
    }

    @Test
    void 防御层_垃圾输出统一降级为PARSE_FAIL() {        assertNull(parser.parseLlmJson("这不是 JSON，模型抽风了"));
        assertNull(parser.parseLlmJson(""));
        assertNull(parser.parseLlmJson(null));
        assertNull(parser.parseLlmJson("{\"intent\":}"));  // 残缺 JSON
        assertEquals("PARSE_FAIL", route(parser.parseLlmJson("随便说点什么")));
    }

    @Test
    void 防御层_imagePrompt超长钳制() {
        String longPrompt = "画".repeat(800);
        JSONObject j = parser.parseLlmJson("{\"intent\":\"image\",\"imagePrompt\":\"" + longPrompt + "\"}");
        assertNotNull(j);
        String prompt = top.dddpeter.himate.service.LlmOutputParser.validString(j, "imagePrompt", 500);
        assertEquals(500, prompt.length(), "超长 imagePrompt 应钳制到 500 字");
    }
}
