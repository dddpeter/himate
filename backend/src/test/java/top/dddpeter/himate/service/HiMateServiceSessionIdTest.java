package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * sessionId 白名单校验：sessionId 会成为记忆文件名/目录键直通落盘，
 * 含路径分隔符/空格/大小写变体的 id 必须在入口被拒，而不是等落盘时串话。
 */
class HiMateServiceSessionIdTest {

    @Test
    void 空值生成UUID_合法值原样放行() {
        assertNotEquals(null, HiMateService.ensureSession(null));
        assertNotEquals(null, HiMateService.ensureSession("  "));
        assertDoesNotThrow(() -> HiMateService.ensureSession("1796453088240-f3sfmq"));
        assertDoesNotThrow(() -> HiMateService.ensureSession("550e8400-e29b-41d4-a716-446655440000"));
    }

    @Test
    void 非法字符一律拒绝() {
        assertThrows(IllegalArgumentException.class, () -> HiMateService.ensureSession("a b"), "空格");
        assertThrows(IllegalArgumentException.class, () -> HiMateService.ensureSession("a/b"), "路径分隔符");
        assertThrows(IllegalArgumentException.class, () -> HiMateService.ensureSession("a\\b"), "反斜杠");
        assertThrows(IllegalArgumentException.class, () -> HiMateService.ensureSession("../evil"), "目录穿越");
        assertThrows(IllegalArgumentException.class, () -> HiMateService.ensureSession("a:b"), "盘符");
        assertThrows(IllegalArgumentException.class, () -> HiMateService.ensureSession("中文会话"), "非 ASCII");
        assertThrows(IllegalArgumentException.class, () -> HiMateService.ensureSession("x".repeat(121)), "超长");
    }
}
