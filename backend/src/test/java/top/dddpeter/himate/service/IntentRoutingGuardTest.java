package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LLM 兜底意图分类的三道守门（2026-12-06「移动过去」事故）：
 * 1) 粘滞过期——classifyByLlm 原直接 get() 不查过期，14 分钟前的过期 prompt（还是润色器
 *    反问句）被当新鲜上下文喂给分类器，「移动过去」被判成图内平移生图；
 * 2) 上下文补全——分类器 ctx 带最近对话，不再只看最近生图 prompt；
 * 3) 锚点守门——无未过期生图上下文时 image 判定降级 chat，交回有完整记忆与
 *    本地命令/文件工具的主 agent（当时 shell 为 auto 模式且目录都在白名单，
 *    一句 move 就能办成的事被送去生成了两张废图）。
 */
class IntentRoutingGuardTest {

    // ==================== isStickyExpired ====================

    @Test
    void 粘滞过期判定() {
        long now = System.currentTimeMillis();
        assertTrue(HiMateService.isStickyExpired(null, now), "空判定为过期");
        assertTrue(HiMateService.isStickyExpired(
                new HiMateService.ImageSticky("描述", now - 6 * 60 * 1000L), now), "6 分钟前超 5 分钟窗口");
        assertFalse(HiMateService.isStickyExpired(
                new HiMateService.ImageSticky("描述", now - 60 * 1000L), now), "1 分钟前在窗口内");
        assertFalse(HiMateService.isStickyExpired(
                new HiMateService.ImageSticky("描述", now - 5 * 60 * 1000L), now), "恰好窗口边界仍有效（严格大于才过期）");
    }

    // ==================== imageIntentUnanchored ====================

    @Test
    void 无未过期生图上下文的_image_判定缺乏锚点() {
        long now = System.currentTimeMillis();
        assertTrue(HiMateService.imageIntentUnanchored(null), "无粘滞 → 需要其他放行依据");
        assertFalse(HiMateService.imageIntentUnanchored(
                new HiMateService.ImageSticky("一只橘猫坐在窗台", now - 60 * 1000L)),
                "窗口内有生图上下文 → image 判定有锚，放行");
    }

    // ==================== explicitImageIntent（2026-12-13 柴犬法师图事故回归） ====================

    @Test
    void 首次明确生图请求凭动词直通_不需要锚点() {
        assertAll(
                () -> assertTrue(HiMateService.explicitImageIntent("帮我生成同一个系列的另外一张这种图片"),
                        "事故原句：分类器判对 image，守门因无上下文一刀切拦死"),
                () -> assertTrue(HiMateService.explicitImageIntent("帮我画一张日落海滩"),
                        "「画一张」是明确生图动词"),
                () -> assertTrue(HiMateService.explicitImageIntent("来一张赛博朋克风的猫"),
                        "「来一张」是 IMAGE_KEYS 命中的口语生图动词"));
    }

    @Test
    void 首次否定语境不直通() {
        assertAll(
                () -> assertFalse(HiMateService.explicitImageIntent("不用生成图片了"),
                        "否定语境不算明确意图，维持守门"),
                () -> assertFalse(HiMateService.explicitImageIntent("别画了，先看这个"),
                        "「别画」是拒绝生成"));
    }

    @Test
    void 无动词短句不直通_锚点守门保留() {
        assertFalse(HiMateService.explicitImageIntent("再来一张"),
                "「再来一张」无生成动词——2026-12-06「移动过去」事故：无锚点不能凭短句放行");
        assertFalse(HiMateService.explicitImageIntent("换个颜色"),
                "延续调图短句仍需粘滞上下文做锚");
        assertFalse(HiMateService.explicitImageIntent("移动过去"),
                "事故句重放：对 chat 提议的确认句，无动词无锚点 → 降级 chat");
    }

    @Test
    void 超长文本与空消息不直通() {
        assertAll(
                () -> assertFalse(HiMateService.explicitImageIntent("帮我生成一张图 ".repeat(2000)),
                        "超长文本是分析素材（2026-12-11 口径），不算明确生图"),
                () -> assertFalse(HiMateService.explicitImageIntent(null)),
                () -> assertFalse(HiMateService.explicitImageIntent("   ")));
    }


    // ==================== recentConversationBlock ====================

    private static Map<String, Object> msg(String role, String content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content);
        return m;
    }

    @Test
    void 按时间序拼接最近对话() {
        List<Object> history = List.of(
                msg("user", "画一张线框图"),
                msg("assistant", "已生成 SVG"),
                msg("user", "记住文件优先存 D:\\data\\files"),
                msg("assistant", "军令已刻入，挪过去说一声就办"));
        String block = HiMateService.recentConversationBlock(history, "移动过去", 4, 300, 1200);
        assertTrue(block.startsWith("【最近对话】"));
        assertTrue(block.contains("用户：画一张线框图"));
        assertTrue(block.contains("助手：已生成 SVG"));
        assertTrue(block.indexOf("画一张线框图") < block.indexOf("说一声就办"), "必须时间序（旧在前）");
        assertTrue(block.contains("说一声就办"), "决定性上下文（未决提议）必须在场");
    }

    @Test
    void 尾部与当前消息重复的条目剔除() {
        // 前端防抖推送可能已把当前消息入库：classify 时不能把待分类消息当历史喂回去
        List<Object> history = List.of(
                msg("user", "上一问"),
                msg("assistant", "上一答"),
                msg("user", "移动过去"));
        String block = HiMateService.recentConversationBlock(history, "移动过去", 4, 300, 1200);
        assertFalse(block.contains("移动过去"));
        assertTrue(block.contains("上一答"));
    }

    @Test
    void 逐条截断与总量钳制() {
        List<Object> history = List.of(
                msg("user", "很长".repeat(300)),          // 600 字，超 300 截断
                msg("assistant", "短回答"),
                msg("user", "第二条"),
                msg("assistant", "第三条"));
        String block = HiMateService.recentConversationBlock(history, null, 4, 300, 40);
        assertFalse(block.contains("很长".repeat(300)), "超长消息必须截断");
        assertTrue(block.contains("第三条"), "预算不够时丢最旧、保最新");
    }

    @Test
    void 只取最近_n_条且跳过杂质() {
        List<Object> history = new ArrayList<>();
        history.add("not-a-map");                     // 非 Map 跳过
        history.add(msg("system", "系统提示"));        // 非 user/assistant 跳过
        history.add(msg("user", "  "));               // 空白跳过
        history.add(msg("user", "问1"));
        history.add(msg("assistant", "答1"));
        history.add(msg("user", "问2"));
        history.add(msg("assistant", "答2"));
        String block = HiMateService.recentConversationBlock(history, null, 2, 300, 1200);
        assertTrue(block.contains("答2"));
        assertFalse(block.contains("问1"), "maxMessages=2 只保留最近两条");
        assertFalse(block.contains("系统提示"));
    }

    @Test
    void 空历史返回空块() {
        assertEquals("", HiMateService.recentConversationBlock(null, null, 4, 300, 1200));
        assertEquals("", HiMateService.recentConversationBlock(List.of(), null, 4, 300, 1200));
    }

    // ==================== 媒体意图排除（2026-12-11 PPT 误触发事故） ====================

    private static final List<String> PPT = List.of("ppt", "幻灯片", "演示文稿", "汇报材料");

    @Test
    void 否定语境整体排除_用户越拒绝越生成的事故回归() {
        assertAll(
                () -> assertTrue(HiMateService.isNegatedMediaRequest("不要生成ppt ，这是个思考文档，我想查问题", PPT),
                        "事故原句：一路生成三份无关 PPT"),
                () -> assertTrue(HiMateService.isNegatedMediaRequest("不要生成幻灯片，这是个思考文档", PPT)),
                () -> assertTrue(HiMateService.isNegatedMediaRequest("不用做演示文稿了", PPT)),
                () -> assertTrue(HiMateService.isNegatedMediaRequest("别给我整汇报材料", PPT)),
                () -> assertFalse(HiMateService.isNegatedMediaRequest("帮我做一份AI趋势的ppt", PPT),
                        "正常请求不排除"),
                () -> assertFalse(HiMateService.isNegatedMediaRequest("不要画图，做个ppt", PPT),
                        "否定词在上一分句，作用不到 ppt——仍应生成"),
                () -> assertFalse(HiMateService.isNegatedMediaRequest("查一下 parseTextFile 为什么失败", PPT),
                        "无关键词命中"),
                () -> assertFalse(HiMateService.isNegatedMediaRequest("", PPT)));
    }

    @Test
    void 否定作用域不跨分句() {
        assertAll(
                () -> assertTrue(HiMateService.isNegatedMediaRequest("不要ppt\n我想查问题", PPT)),
                () -> assertTrue(HiMateService.isNegatedMediaRequest("不需要幻灯片", PPT)),
                () -> assertFalse(HiMateService.isNegatedMediaRequest("不需要。幻灯片先放着", PPT),
                        "句号隔开的「不需要」作用不到下一句的幻灯片"),
                () -> assertFalse(HiMateService.isNegatedMediaRequest("不要拖了，赶紧出幻灯片", PPT),
                        "「不要拖」是否定拖沓，不是否定幻灯片"));
    }

    @Test
    void 代码块内的媒体字样不算生成意图() {
        String msg = "测试失败是因为 `parseTextFile` 没处理 text 类型。\n"
                + "```java\n@Tool(\"解析指定路径的文档（PDF/Word/PPT），返回纯文本\")\npublic String parseDocument()\n```\n"
                + "请帮我定位根因";
        String prose = HiMateService.stripCodeContent(msg);
        assertAll(
                () -> assertFalse(prose.toLowerCase().contains("ppt"), "围栏代码里的 PPT 字样必须剥掉"),
                () -> assertFalse(prose.contains("parseTextFile"), "行内代码同样剥掉"),
                () -> assertFalse(prose.contains("@Tool"), "代码正文不进判定"),
                () -> assertTrue(prose.contains("请帮我定位根因"), "自然语言正文保留"));
    }

    @Test
    void 未闭合围栏按其后全是代码处理() {
        String streaming = "看这段：\n```java\nString s = \"幻灯片\";";
        String prose = HiMateService.stripCodeContent(streaming);
        assertFalse(prose.contains("幻灯片"), "流式中间态的未闭合围栏也要剥——否则半截代码又触发媒体链路");
        assertTrue(prose.contains("看这段"));
    }

    // ==================== 媒体子类型分流（语义判定优先，2026-12-11 二次改造） ====================

    @Test
    void 语义判定的子类型优先于关键词() {
        // 语义模型判 ppt、消息里却没有「ppt」字样：旧实现会在 handleMedia 里按关键词
        // 二次分流，三种都不命中 → 回「请明确你要生成的媒体类型」，判定白费
        assertEquals(HiMateService.MediaKind.PPT,
                HiMateService.resolveMediaKind("把刚才讨论的整理成十页、周一给客户讲的汇报", HiMateService.MediaKind.PPT, false),
                "语义判定为 ppt 时必须优先采纳");
        assertEquals(HiMateService.MediaKind.TTS,
                HiMateService.resolveMediaKind("把上面那段念一遍", HiMateService.MediaKind.TTS, false));
    }

    @Test
    void 无语义判定时关键词兜底() {
        assertAll(
                () -> assertEquals(HiMateService.MediaKind.IMAGE,
                        HiMateService.resolveMediaKind("画一张日落海滩", null, false)),
                () -> assertEquals(HiMateService.MediaKind.TTS,
                        HiMateService.resolveMediaKind("帮我配音", null, false)),
                () -> assertEquals(HiMateService.MediaKind.PPT,
                        HiMateService.resolveMediaKind("做一份关于 AI 趋势的 ppt", null, false)),
                () -> assertNull(HiMateService.resolveMediaKind("帮我看看这段代码为什么报错", null, false),
                        "纯技术排查不该归到任何媒体子类型"),
                () -> assertNull(HiMateService.resolveMediaKind("不要生成 ppt", null, false),
                        "否定语境不兜底成 ppt"),
                () -> assertEquals(HiMateService.MediaKind.IMAGE,
                        HiMateService.resolveMediaKind("再来一张", null, true),
                        "刚生过图时的短句延续走 image"));
    }

    @Test
    void 语义判定不被生图粘滞上下文劫持() {
        // 会话刚生过图，用户明确要 PPT：语义判定优先，不能被 image 上下文抢走
        assertEquals(HiMateService.MediaKind.PPT,
                HiMateService.resolveMediaKind("帮我把这份材料做成汇报", HiMateService.MediaKind.PPT, true));
    }

    @Test
    void 分类器不可用时关键词才兜底() {
        assertAll(
                () -> assertEquals(HiMateService.MediaKind.PPT,
                        HiMateService.fallbackMediaKind("帮我做一份关于 AI 趋势的 PPT"),
                        "分类器挂掉时明确请求不能落进纯聊天"),
                () -> assertEquals(HiMateService.MediaKind.IMAGE,
                        HiMateService.fallbackMediaKind("帮我画一张日落海滩"),
                        "分类器挂掉时明确生图请求也不能落进纯聊天"),
                () -> assertEquals(HiMateService.MediaKind.TTS,
                        HiMateService.fallbackMediaKind("把上面那段念一遍"),
                        "分类器挂掉时明确语音请求也不能落进纯聊天"),
                () -> assertNull(HiMateService.fallbackMediaKind("用 matplotlib 绘制一张折线图"),
                        "统计图是代码绘制，不是文生图"),
                () -> assertNull(HiMateService.fallbackMediaKind("画一张系统架构图"),
                        "结构图是代码绘制，不是文生图"),
                () -> assertNull(HiMateService.fallbackMediaKind("不要生成 ppt"),
                        "否定语境不兜底"),
                () -> assertNull(HiMateService.fallbackMediaKind("`ppt` 这个方法怎么实现的"),
                        "行内代码里的字样不兜底"),
                () -> assertNull(HiMateService.fallbackMediaKind("帮我查一下 parseTextFile 为什么失败")),
                () -> assertNull(HiMateService.fallbackMediaKind("ppt ".repeat(2000)),
                        "超长文本不兜底（粘贴的分析素材）"));
    }

    // ==================== isProviderConfigRequest（2026-12-25 自定义凭证生图事故） ====================

    @Test
    void 贴凭证网关与模型名要求生图_属配置请求不算生图意图() {
        String accident = "sk-hqpk-Z2IrVEs3NER1RW5MUXpBOS9SWWt6VytSOWpjM2JBWFBIc01DTjc2NkFuNWJHb2hjaF"
                + "VraGFxVithVVpHcEdUeUVsRmFXZERjQlo5T2VuakhLM2ZpSDhaK3BWRmR4bmxJZUVqbVJPb3A4YkFNRE04"
                + "VXEvcWZnTXBOUkhpd0NZeVk3RkQ2NS81YkNjRnBod2JQSXZpYkJHNVZMNGc0K3RnYU5FUFZrZitUMHBz"
                + "ZS9VTlJMMGNTMTd0V0RhUGJoZzJUYnZsTDZBPT0=,sensenova/sensenova-u1.6-lite,"
                + "https://hqai-gw-uat.e-hqins.com/openai/v1 用这个模型生成图片试试";
        assertTrue(HiMateService.isProviderConfigRequest(accident),
                "事故原句：贴 Key + 模型名 + 网关要求用它生图，应判配置请求");
        assertAll(
                () -> assertTrue(HiMateService.isProviderConfigRequest(
                                "换成 https://api.example.com/v1 这个网关再生成一张"),
                        "网关 + 「换成」+ 生成动作"),
                () -> assertTrue(HiMateService.isProviderConfigRequest(
                                "用我给的 api_key 和模型名画一张图"),
                        "配置线索 + 配置动作 + 生成动作"),
                () -> assertTrue(HiMateService.isProviderConfigRequest(
                                "接入这个 endpoint 试试生成图片"),
                        "接入动作 + endpoint"),
                () -> assertTrue(HiMateService.isProviderConfigRequest(
                                "用 sensecore-u1.6-lite 生成图片"),
                        "仅模型名形态 + 生成动作也够（模型名即配置线索）"));
    }

    @Test
    void 普通生图请求不被配置否决误伤() {
        assertAll(
                () -> assertFalse(HiMateService.isProviderConfigRequest("帮我画一张日落海滩"),
                        "无配置线索 → 正常生图"),
                () -> assertFalse(HiMateService.isProviderConfigRequest("生成一张橘猫在月球上的图片"),
                        "无配置线索 → 正常生图"),
                () -> assertFalse(HiMateService.isProviderConfigRequest("再来一张，换成蓝色"),
                        "「换成」是改画面颜色，没有配置线索（密钥/网关/模型名）→ 仍是生图"),
                () -> assertFalse(HiMateService.isProviderConfigRequest("这个网关是什么原理，讲一下"),
                        "有配置线索但无生成动作 → 纯问答"),
                () -> assertFalse(HiMateService.isProviderConfigRequest("token 是什么"),
                        "技术术语问答，无配置动作无生成动作"),
                () -> assertFalse(HiMateService.isProviderConfigRequest(null),
                        "空消息不判配置请求"));
    }
}
