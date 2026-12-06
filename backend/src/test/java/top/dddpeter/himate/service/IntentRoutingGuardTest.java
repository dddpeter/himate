package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
        assertTrue(HiMateService.imageIntentUnanchored(null), "无粘滞 → 降级 chat");
        assertFalse(HiMateService.imageIntentUnanchored(
                new HiMateService.ImageSticky("一只橘猫坐在窗台", now - 60 * 1000L)),
                "窗口内有生图上下文 → image 判定有锚，放行");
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
}
