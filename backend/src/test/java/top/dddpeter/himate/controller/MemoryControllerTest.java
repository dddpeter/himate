package top.dddpeter.himate.controller;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import top.dddpeter.himate.memory.OpenVikingClient;
import top.dddpeter.himate.memory.SharedMemorySettings;
import top.dddpeter.himate.memory.UserMemoryStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MemoryController 端点逻辑测试（@TempDir 隔离真实 ~/.himate；OpenViking 指向不可达端口验证降级）。
 *
 * <p>四维度覆盖：
 * <ul>
 *   <li>正向：user-profile / longterm 覆盖写与读取、恰好达上限的边界放行</li>
 *   <li>反向：超上限拒绝且文件不被破坏、DELETE 缺 uri 拒绝</li>
 *   <li>边界：空白内容清空、UTF-8 中文字节计数（每字 3 字节）</li>
 *   <li>异常：OpenViking 不可达时检索返回空、删除降级只读，均不抛异常</li>
 * </ul>
 */
class MemoryControllerTest {

    @TempDir
    Path tempDir;

    /** 不可达端点（连接立即拒绝），用于验证降级路径不抛异常。 */
    private OpenVikingClient newDownClient() {
        return new OpenVikingClient("http://127.0.0.1:1", "", "test", 3);
    }

    private MemoryController newController(boolean ovEnabled) {
        MockEnvironment env = new MockEnvironment().withProperty("himate.memory-dir", tempDir.toString());
        SharedMemorySettings settings = new SharedMemorySettings(
                new SharedMemorySettings.Cfg(ovEnabled, "http://127.0.0.1:1", "", "test", 3));
        return new MemoryController(new UserMemoryStore(env), newDownClient(), settings);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> put(MemoryController c, String path, String content) {
        if (path.endsWith("user-profile")) {
            return c.putUserProfile(Map.of("content", content));
        }
        return c.putLongterm(Map.of("content", content));
    }

    // ==================== 正向 ====================

    @Test
    void putAndGetUserProfile() {
        MemoryController c = newController(false);
        Map<String, Object> result = put(c, "user-profile", "# 用户\n\n- 称呼：小彼\n");
        assertTrue((Boolean) result.get("ok"));
        Map<String, Object> state = c.getUserProfile();
        assertTrue((Boolean) state.get("exists"));
        assertEquals("# 用户\n\n- 称呼：小彼", state.get("content"));
        assertTrue((Integer) state.get("bytes") > 0);
        assertEquals(UserMemoryStore.MAX_USER_BYTES, state.get("maxBytes"));
    }

    @Test
    void putAndGetLongterm() {
        MemoryController c = newController(false);
        assertTrue((Boolean) put(c, "longterm", "- 用户偏好：中文回复").get("ok"));
        Map<String, Object> state = c.getLongterm();
        assertTrue((Boolean) state.get("exists"));
        assertEquals("- 用户偏好：中文回复", state.get("content"));
        assertEquals(UserMemoryStore.MAX_MEMORY_BYTES, state.get("maxBytes"));
    }

    @Test
    void exactlyAtLimitIsAccepted() {
        MemoryController c = newController(false);
        String atLimit = "a".repeat(UserMemoryStore.MAX_USER_BYTES);
        Map<String, Object> result = put(c, "user-profile", atLimit);
        assertTrue((Boolean) result.get("ok"));
        assertEquals(UserMemoryStore.MAX_USER_BYTES, result.get("bytes"));
    }

    // ==================== 反向 ====================

    @Test
    void userProfileOverLimitRejectedAndFileUntouched() {
        MemoryController c = newController(false);
        String original = "原始画像";
        put(c, "user-profile", original);
        String oversized = "a".repeat(UserMemoryStore.MAX_USER_BYTES + 1);
        Map<String, Object> result = put(c, "user-profile", oversized);
        assertFalse((Boolean) result.get("ok"));
        assertTrue(String.valueOf(result.get("error")).contains("上限"));
        // 文件未被破坏
        assertEquals(original, c.getUserProfile().get("content"));
    }

    @Test
    void longtermOverLimitRejected() {
        MemoryController c = newController(false);
        String oversized = "a".repeat(UserMemoryStore.MAX_MEMORY_BYTES + 1);
        Map<String, Object> result = put(c, "longterm", oversized);
        assertFalse((Boolean) result.get("ok"));
        assertFalse((Boolean) c.getLongterm().get("exists"));
    }

    @Test
    void deleteWithoutUriRejected() {
        MemoryController c = newController(true);
        Map<String, Object> result = c.deleteMemory("  ");
        assertFalse((Boolean) result.get("ok"));
        assertTrue(String.valueOf(result.get("error")).contains("uri"));
    }

    // ==================== 边界 ====================

    @Test
    void blankContentClearsFile() {
        MemoryController c = newController(false);
        put(c, "longterm", "- 旧记忆");
        Map<String, Object> result = put(c, "longterm", "  ");
        assertTrue((Boolean) result.get("ok"));
        assertEquals("", c.getLongterm().get("content"));
    }

    @Test
    void utf8ByteCountingForChinese() {
        MemoryController c = newController(false);
        // 2 个中文字符 = 6 字节（每字 UTF-8 占 3 字节），字符长度不能当字节数
        String content = "称呼";
        Map<String, Object> result = put(c, "user-profile", content);
        assertTrue((Boolean) result.get("ok"));
        assertEquals(content.getBytes(StandardCharsets.UTF_8).length, result.get("bytes"));
    }

    @Test
    void searchWithBlankQuerySkipsServiceAndReportsDisabled() {
        MemoryController c = newController(false);
        Map<String, Object> result = c.searchMemories("", 8);
        assertEquals(false, result.get("enabled"));
        assertTrue(((java.util.List<?>) result.get("memories")).isEmpty());
    }

    // ==================== 异常（服务不可达降级） ====================

    @Test
    void searchDegradesToEmptyWhenServiceDown() {
        MemoryController c = newController(true);
        Map<String, Object> result = c.searchMemories("部署环境", 8);
        assertEquals(true, result.get("enabled"));
        assertTrue(((java.util.List<?>) result.get("memories")).isEmpty());
    }

    @Test
    void deleteDegradesToReadOnlyWhenServiceDown() {
        MemoryController c = newController(true);
        Map<String, Object> result = c.deleteMemory("mem://x/1");
        assertFalse((Boolean) result.get("ok"));
        String error = String.valueOf(result.get("error"));
        assertTrue(error.contains("删除失败"));
    }

    @Test
    void deleteRejectedWhenDisabled() {
        MemoryController c = newController(false);
        Map<String, Object> result = c.deleteMemory("mem://x/1");
        assertFalse((Boolean) result.get("ok"));
        assertTrue(String.valueOf(result.get("error")).contains("未启用"));
    }

    // ==================== 共享记忆配置（开关 + 回显 + 连通校验） ====================

    @Test
    void sharedConfigEchoesStoredValuesWithoutApiKey() {
        MockEnvironment env = new MockEnvironment().withProperty("himate.memory-dir", tempDir.toString());
        SharedMemorySettings settings = new SharedMemorySettings(new SharedMemorySettings.Cfg(
                true, "https://viking.example.com", "secret-key", "himate", 7));
        MemoryController c = new MemoryController(new UserMemoryStore(env), newDownClient(), settings);

        Map<String, Object> config = c.getSharedConfig();
        assertEquals(true, config.get("enabled"));
        assertEquals("https://viking.example.com", config.get("baseUrl"));
        assertEquals("himate", config.get("sessionPrefix"));
        assertEquals(7, config.get("searchLimit"));
        assertEquals(true, config.get("hasApiKey"));
        // 密钥本体绝不回显
        assertFalse(config.containsKey("apiKey"));
    }

    @Test
    void saveConfigRejectsMalformedUrl() {
        MemoryController c = newController(false);
        Map<String, Object> result = c.saveSharedConfig(Map.of(
                "enabled", true, "baseUrl", "viking.example.com"));
        assertFalse((Boolean) result.get("ok"));
        assertTrue(String.valueOf(result.get("error")).contains("http"));
    }

    @Test
    void saveConfigEnablesWithoutConnectivityCheck() {
        MemoryController c = newController(false);
        // 保存不做连通验证：服务不可达也已生效，检索侧自行降级
        Map<String, Object> result = c.saveSharedConfig(Map.of(
                "enabled", true, "baseUrl", "http://127.0.0.1:1"));
        assertTrue((Boolean) result.get("ok"));
        assertEquals(true, c.getSharedConfig().get("enabled"));
    }

    @Test
    void saveConfigPersistsAndTakesEffect() {
        MemoryController c = newController(false);
        Map<String, Object> result = c.saveSharedConfig(Map.of(
                "enabled", true, "baseUrl", "http://127.0.0.1:1",
                "sessionPrefix", "team", "searchLimit", 99));
        assertTrue((Boolean) result.get("ok"));
        assertEquals(true, c.getSharedConfig().get("enabled"));
        assertEquals("team", c.getSharedConfig().get("sessionPrefix"));
        // 检索条数钳制到 20
        assertEquals(SharedMemorySettings.MAX_SEARCH_LIMIT, c.getSharedConfig().get("searchLimit"));
    }

    @Test
    void saveConfigKeepsExistingApiKeyWhenBlank() {
        MockEnvironment env = new MockEnvironment().withProperty("himate.memory-dir", tempDir.toString());
        SharedMemorySettings settings = new SharedMemorySettings(new SharedMemorySettings.Cfg(
                false, "http://127.0.0.1:1", "keep-me", "himate", 5));
        MemoryController c = new MemoryController(new UserMemoryStore(env), newDownClient(), settings);

        c.saveSharedConfig(Map.of("enabled", false, "baseUrl", "http://127.0.0.1:2", "apiKey", ""));
        assertEquals("keep-me", settings.current().apiKey());
        assertEquals("http://127.0.0.1:2", settings.current().baseUrl());
    }

    @Test
    void testEndpointReportsUnreachableService() {
        MemoryController c = newController(false);
        Map<String, Object> result = c.testSharedConfig(Map.of("baseUrl", "http://127.0.0.1:1"));
        assertFalse((Boolean) result.get("ok"));
        // readableError 按 cause 链判连接类错误（OpenVikingClient），不受系统 Locale 文案影响
        assertTrue(String.valueOf(result.get("error")).contains("无法连接"),
                "连接拒绝应译为「无法连接服务」，实际: " + result.get("error"));
    }
}
