package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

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
}
