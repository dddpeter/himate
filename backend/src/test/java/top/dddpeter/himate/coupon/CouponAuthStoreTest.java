package top.dddpeter.himate.coupon;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 领券认证存储单测：登录写入 / device_token 稳定性 / logout 语义 / 协议状态持久化。 */
class CouponAuthStoreTest {

    @TempDir
    Path tempDir;

    private CouponAuthStore newStore() {
        return new CouponAuthStore(tempDir.resolve("auth-" + System.nanoTime() + ".json"));
    }

    @Test
    void 登录写入与退出语义() {
        CouponAuthStore store = newStore();
        assertFalse(store.hasToken());
        store.saveLogin("ut-token", "138****5678", "device-1");
        assertTrue(store.hasToken());
        assertEquals("ut-token", store.userToken());
        assertEquals("138****5678", store.phoneMasked());
        store.logout();
        assertFalse(store.hasToken(), "logout 仅清 user_token");
        assertEquals("device-1", store.deviceToken(), "device_token 必须保留（auth.py 语义）");
    }

    @Test
    void 设备号一次生成永不覆盖() {
        CouponAuthStore store = newStore();
        String first = store.ensureDeviceToken("13812345678");
        assertTrue(first.matches("[0-9a-f]{32}"), "device_token 应为 MD5 hex");
        assertEquals(first, store.ensureDeviceToken("13812345678"), "已有设备号必须复用");
        assertEquals(first, store.ensureDeviceToken("13999999999"), "换 seed 也不覆盖");
        // 文件里应有脱敏手机号
        assertEquals("138****5678", store.phoneMasked());
    }

    @Test
    void 协议状态跨实例持久化() {
        String file = tempDir.resolve("terms-" + System.nanoTime() + ".json").toString();
        CouponAuthStore store = new CouponAuthStore(Path.of(file));
        assertFalse(store.termsAccepted());
        store.setTermsAccepted(true);
        assertTrue(new CouponAuthStore(Path.of(file)).termsAccepted(), "重启（新实例）后仍生效");
    }

    @Test
    void 损坏文件先备份再按空处理不会被覆盖() throws Exception {
        Path file = tempDir.resolve("corrupt-" + System.nanoTime() + ".json");
        Files.writeString(file, "{ 这不是合法 JSON", StandardCharsets.UTF_8);
        CouponAuthStore store = new CouponAuthStore(file);
        assertFalse(store.hasToken(), "解析失败按空处理");
        assertFalse(Files.exists(file), "损坏原文件应已改名备份");
        try (var stream = Files.list(file.getParent())) {
            assertTrue(stream.anyMatch(p -> p.getFileName().toString().contains(".corrupt-")),
                    "应留下 .corrupt- 备份供人工恢复");
        }
    }

    @Test
    void md5与脱敏工具() {
        assertEquals("138****5678", CouponAuthStore.mask("13812345678"));
        assertEquals("", CouponAuthStore.mask("123"));
        assertTrue(CouponAuthStore.md5("a").matches("[0-9a-f]{32}"));
    }
}
