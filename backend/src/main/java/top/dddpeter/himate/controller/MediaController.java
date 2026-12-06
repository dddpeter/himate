package top.dddpeter.himate.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.dddpeter.himate.db.MediaProviderStore;
import top.dddpeter.himate.media.MediaCapability;
import top.dddpeter.himate.media.MediaProvider;
import top.dddpeter.himate.media.MediaProviderEntity;
import top.dddpeter.himate.media.MediaProviderRegistry;
import top.dddpeter.himate.media.MediaRequest;
import top.dddpeter.himate.media.MediaResult;
import top.dddpeter.himate.media.MediaSettings;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 媒体 provider 管理端点（PLAN-MEDIA-UI R1）：多实例 CRUD、在线测试、能力级设置。
 *
 * <p>保存/启停/删除后触发 {@link MediaProviderRegistry#reload()}，对所有会话即时生效。
 * 端点在 {@code /api/v1/himate} 管理前缀下，受 {@code LocalOnlyFilter} 本机限制保护。
 */
@RestController
@RequestMapping("/api/v1/himate/media")
public class MediaController {

    private static final Logger log = LoggerFactory.getLogger(MediaController.class);

    /** 支持的厂商类型（前端 type 下拉；预留 dall-e/wanx 扩展位）。 */
    private static final List<String> SUPPORTED_TYPES = List.of("sensenova");

    private final MediaProviderStore store;
    private final MediaProviderRegistry registry;
    private final MediaSettings settings;

    public MediaController(MediaProviderStore store, MediaProviderRegistry registry, MediaSettings settings) {
        this.store = store;
        this.registry = registry;
        this.settings = settings;
    }

    // ==================== 实例 CRUD ====================

    /** 实例列表（api-key 脱敏；含禁用实例）。 */
    @GetMapping("/providers")
    public Map<String, Object> listProviders() {
        List<Map<String, Object>> items = store.list().stream()
                .map(MediaController::masked)
                .toList();
        return Map.of(
                "providers", items,
                "types", SUPPORTED_TYPES,
                "inUse", registry.providers().stream().map(MediaProvider::name).toList());
    }

    /** 新增实例（api-key 明文入库；id 冲突报错）。 */
    @PostMapping("/providers")
    public Map<String, Object> createProvider(@RequestBody Map<String, Object> body) {
        MediaProviderEntity entity = fromBody(body, null);
        if (store.find(entity.id()).isPresent()) {
            throw new IllegalArgumentException("实例 id 已存在：" + entity.id());
        }
        validate(entity);
        store.upsert(entity);
        registry.reload();
        log.info("媒体实例已新增: id={} type={}", entity.id(), entity.type());
        return Map.of("status", "ok", "provider", masked(store.find(entity.id()).orElse(entity)));
    }

    /** 修改实例：api-key 空/打码值 = 保留原值（脱敏回显约定）。 */
    @PutMapping("/providers/{id}")
    public Map<String, Object> updateProvider(@PathVariable String id, @RequestBody Map<String, Object> body) {
        MediaProviderEntity existing = store.find(id)
                .orElseThrow(() -> new IllegalArgumentException("实例不存在：" + id));
        MediaProviderEntity entity = fromBody(body, existing);
        // 实例 id 不可变更（业务主键）；改名走 name 字段
        validate(entity);
        store.upsert(entity);
        registry.reload();
        log.info("媒体实例已更新: id={} type={}", entity.id(), entity.type());
        return Map.of("status", "ok", "provider", masked(store.find(entity.id()).orElse(entity)));
    }

    /** 删除实例（含二次确认由前端保证；default-provider 指向它时自动回退按优先级）。 */
    @DeleteMapping("/providers/{id}")
    public Map<String, Object> deleteProvider(@PathVariable String id) {
        boolean removed = store.delete(id);
        if (removed) {
            // 默认指向被删实例：清空回退按优先级（下次保存界面会重新指向）
            if (id.equalsIgnoreCase(settings.imageDefaultProvider())) {
                settings.saveImageDefaultProvider("");
            }
            registry.reload();
            log.info("媒体实例已删除: id={}", id);
        }
        return Map.of("status", "ok", "removed", removed);
    }

    /** 启停实例（保存即时生效）。缺 enabled 参数按 400 拒绝，不静默当禁用处理。 */
    @PutMapping("/providers/{id}/enabled")
    public Map<String, Object> setEnabled(@PathVariable String id, @RequestBody Map<String, Object> body) {
        MediaProviderEntity existing = store.find(id)
                .orElseThrow(() -> new IllegalArgumentException("实例不存在：" + id));
        Object raw = body == null ? null : body.get("enabled");
        if (raw == null) {
            throw new IllegalArgumentException("缺少 enabled 参数");
        }
        boolean enabled = Boolean.TRUE.equals(raw) || "true".equals(String.valueOf(raw));
        MediaProviderEntity next = new MediaProviderEntity(existing.id(), existing.type(), existing.name(),
                enabled, existing.priority(), existing.endpoint(), existing.apiKey(), existing.model(),
                existing.params(), existing.createdAt(), System.currentTimeMillis());
        store.upsert(next);
        registry.reload();
        log.info("媒体实例{}: {}", enabled ? "启用" : "禁用", id);
        return Map.of("status", "ok", "enabled", enabled);
    }

    // ==================== 在线测试 ====================

    /**
     * 在线测试：真实发一次最小生成请求，回显成功/失败/耗时/错误详情——
     * 「没配 Key 为什么画不了图」在界面上直接可见。禁用/无 Key 的实例直接报配置错误。
     */
    @PostMapping("/providers/{id}/test")
    public Map<String, Object> testProvider(@PathVariable String id) {
        MediaProviderEntity entity = store.find(id)
                .orElseThrow(() -> new IllegalArgumentException("实例不存在：" + id));
        if (!entity.enabled()) {
            return Map.of("success", false, "durationMs", 0, "error", "实例已禁用");
        }
        if (entity.apiKey() == null || entity.apiKey().isBlank()) {
            return Map.of("success", false, "durationMs", 0, "error", "未配置 api-key");
        }
        MediaProvider provider = registry.byId(id)
                .orElseThrow(() -> new IllegalArgumentException("实例 [" + id + "] 未注册（type 无工厂实现）"));
        long start = System.currentTimeMillis();
        // 最小生成请求：真实调用厂商 API（消耗一次生成额度，确保连通性与凭证有效性）
        MediaResult result = provider.generate(
                new MediaRequest("a simple red circle on a white background", MediaCapability.IMAGE, Map.of()));
        long duration = System.currentTimeMillis() - start;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", result.success());
        out.put("durationMs", duration);
        if (result.success()) {
            out.put("location", result.location());
        } else {
            String error = result.errorMessage();
            // 常见误配：画图 Provider 填了 Chat 对话端点——厂商的 400 报「messages 无效」，让人摸不着头脑
            if (error != null && entity.endpoint() != null && entity.endpoint().contains("/chat/")) {
                error = error + "（提示：当前端点是 Chat 对话接口，画图需要图像生成端点与画图模型，"
                        + "如 https://token.sensenova.cn/v1/images/generations + sensenova-u1-fast）";
            }
            out.put("error", error);
        }
        return out;
    }

    // ==================== 能力级设置 ====================

    /** 媒体设置：画图默认 provider（实例 id，空=按优先级）、下载到本地。 */
    @GetMapping("/settings")
    public Map<String, Object> getSettings() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("imageDefaultProvider", settings.imageDefaultProvider());
        out.put("imageDefaultProviderSource", settings.imageDefaultProviderSource());
        out.put("downloadToLocal", settings.downloadToLocal());
        return out;
    }

    @PutMapping("/settings")
    public Map<String, Object> putSettings(@RequestBody Map<String, Object> body) {
        if (body.containsKey("imageDefaultProvider")) {
            Object v = body.get("imageDefaultProvider");
            settings.saveImageDefaultProvider(v == null ? "" : String.valueOf(v));
        }
        if (body.containsKey("downloadToLocal")) {
            Object v = body.get("downloadToLocal");
            boolean value = Boolean.TRUE.equals(v) || "true".equals(String.valueOf(v));
            settings.saveDownloadToLocal(value);
        }
        return getSettings();
    }

    // ==================== 内部 ====================

    /** body → 实体（update 时 base=existing：apiKey 空/打码保留原值，id/type 不可变更）。 */
    private static MediaProviderEntity fromBody(Map<String, Object> body, MediaProviderEntity base) {
        String id = base != null ? base.id() : str(body, "id");
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("实例 id 不能为空");
        }
        String type = base != null ? base.type() : str(body, "type");
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("厂商类型 type 不能为空");
        }
        String name = str(body, "name");
        if (name == null || name.isBlank()) {
            name = id;
        }
        boolean enabled = body.get("enabled") == null
                ? (base == null || base.enabled())
                : truthy(body.get("enabled"));
        int priority = intOf(body.get("priority"), base == null ? 100 : base.priority());
        String endpoint = body.containsKey("endpoint") ? str(body, "endpoint")
                : (base != null ? base.endpoint() : "");
        String apiKey;
        if (base == null) {
            apiKey = str(body, "apiKey");
            if (apiKey == null) {
                apiKey = "";
            }
        } else {
            // 打码值（****开头）或空 = 保留原值；非空且非打码 = 新 Key
            String provided = str(body, "apiKey");
            apiKey = (provided == null || provided.isBlank() || provided.startsWith("****"))
                    ? base.apiKey() : provided;
        }
        String model = body.containsKey("model") ? strOrEmpty(body, "model")
                : (base != null ? base.model() : "");
        Map<String, String> params = paramsOf(body.get("params"), base == null ? Map.of() : base.params());
        long now = System.currentTimeMillis();
        return new MediaProviderEntity(id, type, name, enabled, priority, endpoint, apiKey, model,
                params, base == null ? now : base.createdAt(), now);
    }

    /** 保存前校验：type 白名单 + id 规范。 */
    private static void validate(MediaProviderEntity entity) {
        if (!entity.id().matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}")) {
            throw new IllegalArgumentException("实例 id 只允许字母/数字/./_/-，且以字母或数字开头");
        }
        if (SUPPORTED_TYPES.stream().noneMatch(t -> t.equalsIgnoreCase(entity.type()))) {
            throw new IllegalArgumentException("不支持的厂商类型：" + entity.type() + "（支持：" + SUPPORTED_TYPES + "）");
        }
    }

    /** api-key 脱敏：**** + 尾 4 位；短 Key 全打码；空返回空。 */
    static String mask(String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            return "";
        }
        if (apiKey.length() <= 4) {
            return "****";
        }
        return "****" + apiKey.substring(apiKey.length() - 4);
    }

    /** 实体 → 脱敏 Map（回显契约：apiKey 永远打码）。 */
    private static Map<String, Object> masked(MediaProviderEntity e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", e.id());
        m.put("type", e.type());
        m.put("name", e.name());
        m.put("enabled", e.enabled());
        m.put("priority", e.priority());
        m.put("endpoint", e.endpoint());
        m.put("apiKey", mask(e.apiKey()));
        m.put("model", e.model());
        m.put("params", e.params());
        m.put("createdAt", e.createdAt());
        m.put("updatedAt", e.updatedAt());
        return m;
    }

    private static String str(Map<String, Object> body, String key) {
        Object v = body.get(key);
        return v == null ? null : String.valueOf(v).strip();
    }

    private static String strOrEmpty(Map<String, Object> body, String key) {
        String v = str(body, key);
        return v == null ? "" : v;
    }

    private static boolean truthy(Object v) {
        return Boolean.TRUE.equals(v) || "true".equalsIgnoreCase(String.valueOf(v));
    }

    private static int intOf(Object v, int fallback) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v != null) {
            try {
                return Integer.parseInt(String.valueOf(v).strip());
            } catch (NumberFormatException ignored) {
                // 非法值回退默认
            }
        }
        return fallback;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> paramsOf(Object v, Map<String, String> fallback) {
        if (!(v instanceof Map<?, ?> raw)) {
            return fallback;
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : raw.entrySet()) {
            if (e.getKey() != null && e.getValue() != null) {
                out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
            }
        }
        return out;
    }
}
