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
import top.dddpeter.himate.config.ModelFactory;
import top.dddpeter.himate.db.ModelProviderStore;
import top.dddpeter.himate.model.ModelProfile;
import top.dddpeter.himate.model.ModelProvider;
import top.dddpeter.himate.service.AssistantRegistry;
import top.dddpeter.himate.service.ModelProfileCatalog;

import java.util.List;
import java.util.Map;

/**
 * 模型档案管理接口：CRUD + 连通性测试。
 *
 * <p>任何增删改都会使 AssistantRegistry 中该档案的缓存失效，下一请求即生效，无需重启。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class ModelProfileController {

    private static final Logger log = LoggerFactory.getLogger(ModelProfileController.class);

    private final ModelProfileCatalog catalog;
    private final ModelFactory modelFactory;
    private final AssistantRegistry registry;
    private final ModelProviderStore providerStore;
    private final top.dddpeter.himate.service.ContextWindowResolver contextWindowResolver;

    public ModelProfileController(ModelProfileCatalog catalog,
                                  ModelFactory modelFactory,
                                  AssistantRegistry registry,
                                  ModelProviderStore providerStore,
                                  top.dddpeter.himate.service.ContextWindowResolver contextWindowResolver) {
        this.catalog = catalog;
        this.modelFactory = modelFactory;
        this.registry = registry;
        this.providerStore = providerStore;
        this.contextWindowResolver = contextWindowResolver;
    }

    /** 档案列表（apiKey 脱敏 + 标注当前默认档案）。 */
    @GetMapping("/model-profiles")
    public Map<String, Object> list() {
        String defaultId = catalog.metaStore().getConfig(top.dddpeter.himate.config.AiConfig.DEFAULT_PROFILE_KEY);
        List<Map<String, Object>> profiles = catalog.list().stream()
                .map(p -> {
                    Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("id", p.getId());
                    m.put("name", p.getName());
                    m.put("protocol", p.getProtocol());
                    m.put("baseUrl", p.getBaseUrl());
                    m.put("model", p.getModel());
                    m.put("maxTokens", p.getMaxTokens());
                    m.put("apiKeyMasked", maskKey(p.getApiKey()));
                    m.put("hasApiKey", p.getApiKey() != null && !p.getApiKey().isBlank());
                    // HQAI 双凭证（PLAN-MEDIA-UI R3）：脱敏回显 + 是否已配置（档案自带或 env 兜底）
                    boolean hqaiEnvFallback = p.isHqai()
                            && (p.getKeyId() == null || p.getKeyId().isBlank())
                            && hasText(System.getenv("HQAI_KEY_ID"));
                    m.put("keyIdMasked", maskKey(p.getKeyId()));
                    m.put("hasKeyId", (p.getKeyId() != null && !p.getKeyId().isBlank()) || hqaiEnvFallback);
                    m.put("isDefault", p.getId().equals(defaultId));
                    m.put("streaming", p.streamingEnabled());
                    m.put("reasoning", p.reasoningEnabled());
                    m.put("contextWindow", p.getContextWindow());
                    m.put("vision", p.visionEnabled());
                    m.put("visionExplicit", p.getVision() != null);
                    m.put("visionPassthrough", p.visionPassthroughEnabled());
                    m.put("enabled", p.enabledOrDefault());
                    // 提供商标识（徽章三处统一：选择器/聊天气泡/设置页）
                    m.put("providerId", p.getProviderId());
                    m.put("providerName", p.getProviderName());
                    m.put("providerColor", p.getProviderColor());
                    return m;
                })
                .toList();
        return Map.of("profiles", profiles, "defaultId", defaultId == null ? "" : defaultId,
                "providers", providerViews());
    }

    /** 提供商视图（apiKey/keyId/secretKey 脱敏 + 挂靠档案数）。 */
    private List<Map<String, Object>> providerViews() {
        return providerStore.list().stream()
                .map(g -> {
                    Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("id", g.getId());
                    m.put("name", g.getName());
                    m.put("protocol", g.getProtocol());
                    m.put("baseUrl", g.getBaseUrl());
                    m.put("apiKeyMasked", maskKey(g.getApiKey()));
                    m.put("hasApiKey", hasText(g.getApiKey()));
                    m.put("keyIdMasked", maskKey(g.getKeyId()));
                    m.put("hasKeyId", hasText(g.getKeyId()));
                    m.put("hasSecretKey", hasText(g.getSecretKey()));
                    m.put("color", g.getColor());
                    m.put("modelCount", providerStore.countProfiles(g.getId()));
                    return m;
                })
                .toList();
    }

    /** 提供商列表（独立端点：设置页提供商管理区用）。 */
    @GetMapping("/model-providers-groups")
    public Map<String, Object> listProviders() {
        return Map.of("providers", providerViews());
    }

    /** 新增/更新提供商（无 id 自动生成；name/color 留空按注册表推导；凭证留空 = 保留原值）。 */
    @PostMapping("/model-providers-groups")
    public Map<String, Object> upsertProvider(@RequestBody ModelProvider provider) {
        if (provider.getProtocol() == null || provider.getProtocol().isBlank()) {
            return Map.of("ok", false, "error", "协议不能为空");
        }
        ModelProvider saved = providerStore.upsert(provider);
        // 提供商凭证变了，其下所有档案的模型缓存全部失效（凭证是提供商事实源）
        for (ModelProfile p : catalog.list()) {
            if (saved.getId().equals(p.getProviderId())) {
                registry.invalidateProfile(p.getId());
            }
        }
        return Map.of("status", "ok", "id", saved.getId(), "name", saved.getName(), "color", saved.getColor());
    }

    /** 删除提供商：下面还挂有模型档案时拒绝，避免凭证悬空。 */
    @DeleteMapping("/model-providers-groups/{id}")
    public Map<String, Object> deleteProvider(@PathVariable String id) {
        long count = providerStore.countProfiles(id);
        if (count > 0) {
            return Map.of("ok", false, "error", "该提供商下还有 " + count + " 个模型，先删除它们再删提供商");
        }
        boolean removed = providerStore.delete(id);
        return Map.of("ok", removed, "error", removed ? "" : "提供商不存在");
    }

    /** apiKey 脱敏：只留前 4 后 4。 */
    private static String maskKey(String key) {
        if (key == null || key.isBlank()) {
            return "";
        }
        if (key.length() <= 8) {
            return "****";
        }
        return key.substring(0, 4) + "****" + key.substring(key.length() - 4);
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    /** 保存/测试前的凭证预填：providerId 已指定且凭证字段为空时，从提供商带出（凭证是提供商事实源）。 */
    private void fillFromProvider(ModelProfile profile) {
        if (profile.getProviderId() == null || profile.getProviderId().isBlank()) {
            return;
        }
        ModelProvider g = providerStore.findById(profile.getProviderId());
        if (g == null) {
            return;
        }
        if (!hasText(profile.getProtocol())) {
            profile.setProtocol(g.getProtocol());
        }
        if (!hasText(profile.getBaseUrl())) {
            profile.setBaseUrl(g.getBaseUrl());
        }
        if (!hasText(profile.getApiKey())) {
            profile.setApiKey(g.getApiKey());
        }
        if (!hasText(profile.getKeyId())) {
            profile.setKeyId(g.getKeyId());
        }
        if (!hasText(profile.getSecretKey())) {
            profile.setSecretKey(g.getSecretKey());
        }
    }

    /** 新增/更新档案（无 id 自动生成）。更新时 apiKey 留空 = 保留原值。setDefault=true 同时设为默认。 */
    @PostMapping("/model-profiles")
    public Map<String, Object> upsert(@RequestBody ModelProfile profile) {
        boolean isNew = profile.getId() == null || profile.getId().isBlank();
        if (isNew) {
            fillFromProvider(profile);
            modelFactory.validate(profile);
        } else {
            // 编辑：apiKey / baseUrl 留空时保留原值后再校验
            ModelProfile existing = catalog.findById(profile.getId());
            if (existing != null) {
                if (profile.getProviderId() == null || profile.getProviderId().isBlank()) {
                    profile.setProviderId(existing.getProviderId());
                }
                if (profile.getApiKey() == null || profile.getApiKey().isBlank()) {
                    profile.setApiKey(existing.getApiKey());
                }
                if (profile.getBaseUrl() == null || profile.getBaseUrl().isBlank()) {
                    profile.setBaseUrl(existing.getBaseUrl());
                }
                // HQAI 双凭证：空 = 保留原值（打码/留空提交约定，与 apiKey 同口径）
                if (profile.getKeyId() == null || profile.getKeyId().isBlank()) {
                    profile.setKeyId(existing.getKeyId());
                }
                if (profile.getSecretKey() == null || profile.getSecretKey().isBlank()) {
                    profile.setSecretKey(existing.getSecretKey());
                }
            }
            // 用户在表单里把档案换挂到其他提供商：协议/端点无条件跟随新提供商——providerId
            // 变了之后旧档案行的 protocol/baseUrl 是脏数据（若提供商 baseUrl 为空，留空保留
            // 语义会把旧端点混着新提供商的凭证存库，读回「旧端点+新 key」的混拼配置）。
            // 凭证字段仍只填空（有明文提交时不覆盖用户输入）；随后 validate 钳制。
            if (existing != null && profile.getProviderId() != null
                    && !profile.getProviderId().isBlank()
                    && !profile.getProviderId().equals(existing.getProviderId())) {
                ModelProvider newProvider = providerStore.findById(profile.getProviderId());
                if (newProvider == null) {
                    // 提供商在表单打开期间被删（幽灵 id）：回退为「未换挂」，沿用原挂靠，
                    // 端点照旧保留——不能拿空端点把原值抹掉
                    profile.setProviderId(existing.getProviderId());
                } else {
                    profile.setProtocol(newProvider.getProtocol());
                    profile.setBaseUrl(newProvider.getBaseUrl());
                    fillFromProvider(profile);
                }
            }
            modelFactory.validate(profile);
        }
        ModelProfile saved = catalog.upsert(profile);
        // 档案缺上下文窗口且具备探测条件（openai 协议）时从端点 /models 反查补全；失败保持缺省
        if (saved.getContextWindow() == null && contextWindowResolver.eligible(saved)) {
            Long cw = contextWindowResolver.lookup(saved.getBaseUrl(), saved.getApiKey(), saved.getModel());
            if (cw != null) {
                saved.setContextWindow(cw);
                catalog.upsert(saved);
                log.info("档案上下文窗口已自动补全: name={} ctx={}", saved.getName(), cw);
            }
        }
        registry.invalidateProfile(saved.getId());
        if (Boolean.TRUE.equals(profile.getSetDefault())) {
            catalog.metaStore().putConfig(
                    top.dddpeter.himate.config.AiConfig.DEFAULT_PROFILE_KEY, saved.getId());
            registry.invalidateDefault();
            log.info("已设为默认模型档案: {}", saved.getName());
        }
        log.info("模型档案已保存: id={} name={} protocol={}", saved.getId(), saved.getName(), saved.getProtocol());
        return Map.of("status", "ok", "id", saved.getId());
    }

    /** 删除档案。 */
    /**
     * 启用/关闭模型档案。
     *
     * <p>关闭后：不出现在聊天页模型选择器；若被关闭的正好是默认档案，
     * 默认指针会改指向第一个仍启用的档案（没有可用档案时清空指针，回退 demo 行为）。
     */
    @PutMapping("/model-profiles/{id}/enabled")
    public Map<String, Object> setEnabled(@PathVariable String id, @RequestBody Map<String, Object> body) {
        ModelProfile existing = catalog.findById(id);
        if (existing == null) {
            return Map.of("ok", false, "error", "档案不存在");
        }
        Object raw = body.get("enabled");
        boolean enabled = raw == null || Boolean.parseBoolean(String.valueOf(raw));
        existing.setEnabled(enabled);
        catalog.upsert(existing);
        String defaultId = catalog.metaStore()
                .getConfig(top.dddpeter.himate.config.AiConfig.DEFAULT_PROFILE_KEY);
        if (!enabled && id.equals(defaultId)) {
            String next = catalog.list().stream()
                    .filter(p -> !id.equals(p.getId()) && p.enabledOrDefault())
                    .map(ModelProfile::getId)
                    .findFirst().orElse(null);
            catalog.metaStore().putConfig(
                    top.dddpeter.himate.config.AiConfig.DEFAULT_PROFILE_KEY, next == null ? "" : next);
            defaultId = next;
            log.info("默认档案被关闭，改指向: {}", next);
        }
        return Map.of("ok", true, "enabled", enabled, "defaultId", defaultId == null ? "" : defaultId);
    }

    @DeleteMapping("/model-profiles/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        boolean removed = catalog.delete(id);
        registry.invalidateProfile(id);
        return Map.of("status", "ok", "removed", removed);
    }

    /** 连通性测试：用档案发一条最小请求（15s 超时）。已有档案 apiKey 留空 = 用库中原值测试；
     *  未保存的新档案指定 providerId 时用提供商凭证测试。 */
    @PostMapping("/model-profiles/test")
    public Map<String, Object> test(@RequestBody ModelProfile profile) {
        if (profile.getId() != null && !profile.getId().isBlank()
                && (profile.getApiKey() == null || profile.getApiKey().isBlank())) {
            ModelProfile existing = catalog.findById(profile.getId());
            if (existing != null) {
                profile.setApiKey(existing.getApiKey());
            }
        } else {
            fillFromProvider(profile);
        }
        modelFactory.validate(profile);
        try {
            String reply = modelFactory.testChatModel(profile)
                    .chat("回复“ok”两个字母即可，不要输出其他内容。");
            return Map.of("ok", true, "reply", reply == null ? "" : reply.trim());
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("模型连通性测试失败: name={} error={}", profile.getName(), msg);
            return Map.of("ok", false, "error", msg);
        }
    }

    /**
     * 从 OpenAI 兼容端点发现模型：服务端代理 GET {baseUrl}/models（标准 /v1/models 协议），
     * 返回该端点真实可用的模型清单。凭证只经服务端转发，不落库（测试用途）。
     * 指定 providerId 时端点/凭证从已存提供商带出（界面选提供商导入，免重复输入）。
     */
    @PostMapping("/model-catalog/discover")
    public Map<String, Object> discover(@RequestBody Map<String, Object> body) {
        String baseUrl = String.valueOf(body.getOrDefault("baseUrl", "")).trim();
        String apiKey = String.valueOf(body.getOrDefault("apiKey", "")).trim();
        // 注意 getOrDefault 对「键存在但值为 null」返回 null，String.valueOf 会得到 "null" 字面量
        String providerId = String.valueOf(body.getOrDefault("providerId", "")).trim();
        if (providerId.isBlank() || "null".equals(providerId)) {
            providerId = "";
        }
        if (!providerId.isEmpty()) {
            ModelProvider g = providerStore.findById(providerId);
            if (g != null) {
                if (baseUrl.isEmpty() && g.getBaseUrl() != null) {
                    baseUrl = g.getBaseUrl().trim();
                }
                if (apiKey.isEmpty() && g.getApiKey() != null) {
                    apiKey = g.getApiKey().trim();
                }
            }
        }
        if (baseUrl.isEmpty()) {
            return Map.of("ok", false, "error", "baseUrl 不能为空");
        }
        String url = baseUrl.endsWith("/") ? baseUrl + "models" : baseUrl + "/models";
        try {
            var conn = (java.net.HttpURLConnection) new java.net.URI(url).toURL().openConnection();
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(15_000);
            if (!apiKey.isBlank()) {
                conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            }
            int code = conn.getResponseCode();
            if (code != 200) {
                String detail = new String(conn.getErrorStream() == null
                        ? new byte[0] : conn.getErrorStream().readAllBytes());
                return Map.of("ok", false, "error", "端点返回 HTTP " + code
                        + (detail.isBlank() ? "" : "：" + detail.substring(0, Math.min(200, detail.length()))));
            }
            com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
            com.fasterxml.jackson.databind.JsonNode root = om.readTree(conn.getInputStream());
            java.util.List<Map<String, Object>> models = new java.util.ArrayList<>();
            for (com.fasterxml.jackson.databind.JsonNode n : root.path("data")) {
                Map<String, Object> m = new java.util.LinkedHashMap<>();
                m.put("id", n.path("id").asText());
                m.put("ownedBy", n.path("owned_by").asText(""));
                // 别名探测（context_length / context_window / max_input_tokens 等）；
                // 拿不到就留空，交给用户在设置里手填，不猜测
                m.put("contextWindow", top.dddpeter.himate.model.ModelCatalogParser.contextWindow(n));
                m.put("maxTokens", top.dddpeter.himate.model.ModelCatalogParser.maxOutputTokens(n));
                models.add(m);
            }
            models.sort(java.util.Comparator.comparing(a -> String.valueOf(a.get("id"))));
            return Map.of("ok", true, "baseUrl", baseUrl, "models", models);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("端点模型发现失败: {} {}", baseUrl, msg);
            return Map.of("ok", false, "error", msg);
        }
    }
}
