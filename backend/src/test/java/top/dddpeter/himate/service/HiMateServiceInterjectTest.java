package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 插话 owner 收口单测（PLAN-MULTI-CLIENT-SESSION R1）：
 * {@link HiMateService#interjectOwnerError} 纯函数判定——双方都声明 clientId 且不一致才拒
 * NOT_OWNER，任一为空（无头旧端）放行。
 */
class HiMateServiceInterjectTest {

    @Test
    void 观看端插话被拒NOT_OWNER() {
        assertEquals("NOT_OWNER", HiMateService.interjectOwnerError("device-A", "device-B"));
    }

    @Test
    void 发起端本人插话放行() {
        assertNull(HiMateService.interjectOwnerError("device-A", "device-A"));
    }

    @Test
    void 无头旧端放行_owner为空() {
        assertNull(HiMateService.interjectOwnerError("", "device-B"));
        assertNull(HiMateService.interjectOwnerError(null, "device-B"));
    }

    @Test
    void 无头调用方放行_caller为空() {
        assertNull(HiMateService.interjectOwnerError("device-A", ""));
        assertNull(HiMateService.interjectOwnerError("device-A", null));
    }

    @Test
    void 空白与null等价_双方空白放行() {
        assertNull(HiMateService.interjectOwnerError("  ", "device-B"));
        assertNull(HiMateService.interjectOwnerError("device-A", "  "));
        assertEquals("NOT_OWNER", HiMateService.interjectOwnerError(" device-A ", "device-B"));
    }

    // ==================== 方案 C：插话续跑闸（PLAN-INTERJECT-MEMORY-PERSIST） ====================

    /** 首段 + 未消化插话 → 续跑。 */
    @Test
    void 首段有未消化插话触发续跑() {
        assertTrue(HiMateService.interjectionResumeGateApplies(null, true));
    }

    /** 插话全部已消化 → 正常收尾。 */
    @Test
    void 插话全部已消化不触发续跑() {
        assertEquals(false, HiMateService.interjectionResumeGateApplies(null, false));
    }

    /** 续跑段再遇未消化插话 → 不接力（防无限续跑）。 */
    @Test
    void 续跑段不再接力() {
        assertEquals(false, HiMateService.interjectionResumeGateApplies(1, true));
        assertEquals(false, HiMateService.interjectionResumeGateApplies(20, true));
    }

    /** 续跑段且无未消化插话 → 不触发。 */
    @Test
    void 续跑段无插话不触发() {
        assertEquals(false, HiMateService.interjectionResumeGateApplies(1, false));
    }
}
