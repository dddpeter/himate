package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 后端自动续跑资格判定单测（PLAN-SUBAGENT-MVP P2-1 阶段 A）。
 * 覆盖段号推进、上限、续跑消息构造三处纯逻辑。
 */
class BackendAutoResumeRulesTest {

    @Test
    void 段号推进首段为一且逐段递增() {
        assertEquals(1, HiMateService.nextResumeSegment(null));
        assertEquals(1, HiMateService.nextResumeSegment(0));
        assertEquals(2, HiMateService.nextResumeSegment(1));
        assertEquals(21, HiMateService.nextResumeSegment(20));
    }

    @Test
    void 段数上限与前端同档二十() {
        assertEquals(20, HiMateService.BACKEND_RESUME_MAX_SEGMENTS);
        assertTrue(HiMateService.nextResumeSegment(19) <= HiMateService.BACKEND_RESUME_MAX_SEGMENTS,
                "第 20 段仍在上限内");
        assertTrue(HiMateService.nextResumeSegment(20) > HiMateService.BACKEND_RESUME_MAX_SEGMENTS,
                "第 21 段越界即停手交人工");
    }

    @Test
    void 续跑消息有目标带目标无目标退化() {
        assertEquals("继续当前任务：修 bug", HiMateService.resumeMessageOf("修 bug"));
        assertEquals("继续", HiMateService.resumeMessageOf(null));
        assertEquals("继续", HiMateService.resumeMessageOf("   "));
    }

    @Test
    void 门禁只拦外部续跑请求() {
        // 前端续跑请求：需要门禁（与后端兜底互斥）
        assertTrue(HiMateService.autoResumeGateApplies(false, 1));
        assertTrue(HiMateService.autoResumeGateApplies(false, 20));
        // 后端自己的续跑：已持权，不得被门禁自拒
        assertEquals(false, HiMateService.autoResumeGateApplies(true, 1));
        // 非续跑请求：不涉及互斥
        assertEquals(false, HiMateService.autoResumeGateApplies(false, null));
        assertEquals(false, HiMateService.autoResumeGateApplies(false, 0));
    }
}
