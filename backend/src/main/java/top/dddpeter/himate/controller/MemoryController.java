package top.dddpeter.himate.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import top.dddpeter.himate.memory.OpenVikingClient;
import top.dddpeter.himate.memory.SharedMemorySettings;
import top.dddpeter.himate.memory.UserMemoryStore;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 记忆管理端点（PLAN-V3 R2）：本机用户记忆可视可管 + 共享记忆配置/检索/删除。
 *
 * <p>本机两层复用 {@link UserMemoryStore} 的 8KB/16KB 钳制；PUT 为整体覆盖写
 * （与 LLM 工具 rewriteMemory 同语义），空白内容视为清空文件。
 * 记忆由 AssistantRegistry 每请求即时读取注入，此处修改后下一轮对话立即生效，无需失效缓存。
 *
 * <p>共享记忆配置落 {@link SharedMemorySettings}（SQLite app_config）：开关与连接信息
 * 在管理界面维护，保存前先做连通性验证；apiKey 永不回显，只暴露 hasApiKey。
 * 服务不可用时检索返回空、删除降级只读，永不抛 500。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class MemoryController {

    private static final Logger log = LoggerFactory.getLogger(MemoryController.class);

    private final UserMemoryStore store;
    private final OpenVikingClient openViking;
    private final SharedMemorySettings sharedSettings;

    public MemoryController(UserMemoryStore store,
                            OpenVikingClient openViking,
                            SharedMemorySettings sharedSettings) {
        this.store = store;
        this.openViking = openViking;
        this.sharedSettings = sharedSettings;
    }

    // ==================== 本机用户记忆 ====================

    /** 用户画像（USER.md）状态与内容。 */
    @GetMapping("/memory/user-profile")
    public Map<String, Object> getUserProfile() {
        return fileState(store.userExists(), store.readUser(), UserMemoryStore.MAX_USER_BYTES);
    }

    /** 覆盖写用户画像（空白内容 = 清空）。 */
    @PutMapping("/memory/user-profile")
    public Map<String, Object> putUserProfile(@RequestBody Map<String, String> body) {
        return writeMemoryFile(true, body.get("content"));
    }

    /** 长期记忆（MEMORY.md）状态与内容。 */
    @GetMapping("/memory/longterm")
    public Map<String, Object> getLongterm() {
        return fileState(store.memoryExists(), store.readMemory(), UserMemoryStore.MAX_MEMORY_BYTES);
    }

    /** 覆盖写长期记忆（整体重写/精简合并语义；空白内容 = 清空）。 */
    @PutMapping("/memory/longterm")
    public Map<String, Object> putLongterm(@RequestBody Map<String, String> body) {
        return writeMemoryFile(false, body.get("content"));
    }

    private Map<String, Object> fileState(boolean exists, String content, int maxBytes) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("content", content == null ? "" : content);
        m.put("exists", exists);
        m.put("bytes", content == null ? 0 : content.getBytes(StandardCharsets.UTF_8).length);
        m.put("maxBytes", maxBytes);
        return m;
    }

    private Map<String, Object> writeMemoryFile(boolean userProfile, String content) {
        String value = content == null ? "" : content;
        int maxBytes = userProfile ? UserMemoryStore.MAX_USER_BYTES : UserMemoryStore.MAX_MEMORY_BYTES;
        int bytes = value.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > maxBytes) {
            return Map.of("ok", false,
                    "error", "内容 %d 字节，超出上限 %d 字节，请精简后保存。".formatted(bytes, maxBytes));
        }
        try {
            if (userProfile) {
                store.writeUser(value);
            } else {
                store.writeMemory(value);
            }
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("记忆文件写入失败: file={} {}", userProfile ? "USER.md" : "MEMORY.md", msg);
            return Map.of("ok", false, "error", "写入失败：" + msg);
        }
        log.info("记忆文件经管理界面更新: file={} bytes={}", userProfile ? "USER.md" : "MEMORY.md", bytes);
        return Map.of("ok", true, "bytes", bytes);
    }

    // ==================== 团队共享记忆配置 ====================

    /** 共享记忆连接配置（回显；apiKey 只给 hasApiKey 标记）。 */
    @GetMapping("/memory/shared/config")
    public Map<String, Object> getSharedConfig() {
        return sharedSettings.describe();
    }

    /**
     * 保存共享记忆配置并即时生效。
     *
     * <p>body：{enabled, baseUrl, apiKey, sessionPrefix, searchLimit}。
     * apiKey 留空表示沿用已保存的密钥（界面不回显密钥，避免泄露）。
     * 保存即生效，不做连通性验证；连不上时检索侧自行降级（返回空 / 删除只读）。
     */
    @PutMapping("/memory/shared/config")
    public Map<String, Object> saveSharedConfig(@RequestBody Map<String, Object> body) {
        SharedMemorySettings.Cfg candidate;
        try {
            candidate = cfgFromBody(body, sharedSettings.current());
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "error", e.getMessage());
        }

        try {
            sharedSettings.save(candidate);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("共享记忆配置保存失败: {}", msg);
            return Map.of("ok", false, "error", "保存失败：" + msg);
        }

        Map<String, Object> m = new LinkedHashMap<>(sharedSettings.describe());
        m.put("ok", true);
        m.put("message", candidate.enabled()
                ? "已保存并启用，下一轮对话即生效。"
                : "已保存，共享记忆当前为关闭状态。");
        return m;
    }

    /** 只验证连通性，不保存（界面的「测试连接」按钮；保存流程不依赖它）。 */
    @PostMapping("/memory/shared/config/test")
    public Map<String, Object> testSharedConfig(@RequestBody Map<String, Object> body) {
        SharedMemorySettings.Cfg candidate;
        try {
            candidate = cfgFromBody(body, sharedSettings.current());
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "error", e.getMessage());
        }
        OpenVikingClient.TestResult result = openViking.test(candidate);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", result.ok());
        if (result.ok()) {
            m.put("message", "连接正常（测试检索命中 " + result.hits() + " 条）。");
        } else {
            m.put("error", result.error());
        }
        return m;
    }

    /** 解析请求体为候选配置；地址格式非法时抛 IllegalArgumentException。 */
    private SharedMemorySettings.Cfg cfgFromBody(Map<String, Object> body, SharedMemorySettings.Cfg existing) {
        String baseUrl = str(body.get("baseUrl"));
        if (baseUrl.isEmpty()) {
            throw new IllegalArgumentException("服务地址不能为空");
        }
        if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
            throw new IllegalArgumentException("服务地址需以 http:// 或 https:// 开头");
        }
        String apiKey = str(body.get("apiKey"));
        if (apiKey.isEmpty()) {
            apiKey = existing.apiKey();
        }
        String sessionPrefix = str(body.get("sessionPrefix"));
        int limit = intValue(body.get("searchLimit"), existing.searchLimit());
        boolean enabled = body.get("enabled") == null
                ? existing.enabled()
                : Boolean.parseBoolean(String.valueOf(body.get("enabled")));
        return new SharedMemorySettings.Cfg(enabled, baseUrl, apiKey, sessionPrefix, limit).normalized();
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static int intValue(Object v, int fallback) {
        if (v == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    // ==================== 团队共享记忆检索/删除（OpenViking 代理） ====================

    /**
     * 共享记忆检索代理。query 为空时不请求服务，仅返回启用状态（供界面降级判断）。
     * 服务不可用时返回空列表（不抛异常）。
     */
    @GetMapping("/memories")
    public Map<String, Object> searchMemories(@RequestParam(defaultValue = "") String query,
                                              @RequestParam(defaultValue = "8") int limit) {
        Map<String, Object> m = new LinkedHashMap<>();
        boolean enabled = sharedSettings.enabled();
        m.put("enabled", enabled);
        String q = query == null ? "" : query.trim();
        List<Map<String, Object>> hits = List.of();
        if (enabled && !q.isEmpty()) {
            hits = openViking.search(q, limit).stream()
                    .map(h -> {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("uri", h.uri());
                        item.put("score", h.score());
                        item.put("abstract", h.abstractText());
                        return item;
                    })
                    .toList();
        }
        m.put("memories", hits);
        return m;
    }

    /** 删除一条共享记忆（契约未实测，失败降级只读并返回可读错误）。 */
    @DeleteMapping("/memories")
    public Map<String, Object> deleteMemory(@RequestParam String uri) {
        if (uri == null || uri.isBlank()) {
            return Map.of("ok", false, "error", "uri 不能为空");
        }
        if (!sharedSettings.enabled()) {
            return Map.of("ok", false, "error", "共享记忆未启用");
        }
        OpenVikingClient.DeleteResult result = openViking.deleteMemory(uri.trim());
        if (result.ok()) {
            log.info("共享记忆已删除: uri={}", uri.trim());
            return Map.of("ok", true);
        }
        return Map.of("ok", false, "error", "删除失败（服务端降级为只读）：" + result.error());
    }
}
