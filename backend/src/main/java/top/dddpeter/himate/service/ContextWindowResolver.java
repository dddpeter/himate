package top.dddpeter.himate.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.model.ModelProfile;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

/**
 * 模型上下文窗口解析器：按档案模型名从 OpenAI 兼容端点 GET {baseUrl}/models 反查
 * context_length，用于档案缺省 contextWindow 时的自动补全。
 *
 * <p>两个触发时机：
 * <ol>
 *   <li>启动后后台任务：为存量缺窗口的 openai 协议档案一次性补全（失败等下次启动再试）；</li>
 *   <li>档案保存时：新档案/编辑档案缺窗口时顺手补全（由 ModelProfileController 调用）。</li>
 * </ol>
 *
 * <p>仅处理 openai 协议且 baseUrl/apiKey 齐全的档案：hqai 走 passthrough 专用路径无 /models，
 * demo 端点无意义。
 */
@Component
public class ContextWindowResolver {

    private static final Logger log = LoggerFactory.getLogger(ContextWindowResolver.class);

    private final ModelProfileCatalog catalog;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ctx-window-backfill");
        t.setDaemon(true);
        return t;
    });

    public ContextWindowResolver(ModelProfileCatalog catalog) {
        this.catalog = catalog;
    }

    /** 启动就绪后后台补全存量档案（不阻塞启动；失败静默，下次启动重试）。 */
    @EventListener(ApplicationReadyEvent.class)
    public void backfillOnStartup() {
        List<ModelProfile> pending = catalog.list().stream()
                .filter(this::eligible)
                .filter(p -> p.getContextWindow() == null)
                .toList();
        if (pending.isEmpty()) {
            return;
        }
        log.info("后台补全上下文窗口: {} 个档案待探测", pending.size());
        executor.submit(() -> {
            for (ModelProfile p : pending) {
                Long cw = lookup(p.getBaseUrl(), p.getApiKey(), p.getModel());
                if (cw != null) {
                    p.setContextWindow(cw);
                    catalog.upsert(p);
                    log.info("档案上下文窗口已补全: name={} model={} ctx={}", p.getName(), p.getModel(), cw);
                } else {
                    log.info("档案上下文窗口探测失败（保持缺省）: name={} model={}", p.getName(), p.getModel());
                }
            }
        });
    }

    /** 档案是否具备探测条件：openai 协议 + baseUrl/apiKey 齐全。 */
    public boolean eligible(ModelProfile p) {
        return p != null
                && ModelProfile.PROTOCOL_OPENAI.equalsIgnoreCase(p.getProtocol())
                && p.getBaseUrl() != null && !p.getBaseUrl().isBlank()
                && p.getApiKey() != null && !p.getApiKey().isBlank();
    }

    /**
     * 按模型名反查上下文窗口。精确匹配优先；无精确匹配时若存储名带 provider 前缀
     * （形如 "prefix/name"），对短名做唯一后缀匹配（恰好一个候选才采纳，防错绑）。
     * 端点不可达/不支持 /models 返回 null。
     */
    public Long lookup(String baseUrl, String apiKey, String model) {
        if (baseUrl == null || baseUrl.isBlank() || model == null || model.isBlank()) {
            return null;
        }
        String url = baseUrl.endsWith("/") ? baseUrl + "models" : baseUrl + "/models";
        try {
            var conn = (java.net.HttpURLConnection) new java.net.URI(url).toURL().openConnection();
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(15_000);
            if (apiKey != null && !apiKey.isBlank()) {
                conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            }
            int code = conn.getResponseCode();
            if (code != 200) {
                log.debug("端点 /models 返回 HTTP {}: {}", code, url);
                return null;
            }
            com.fasterxml.jackson.databind.JsonNode root =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(conn.getInputStream());
            Long exact = null;
            java.util.List<Long> suffixHits = new java.util.ArrayList<>();
            String shortName = model.contains("/") ? model.substring(model.lastIndexOf('/') + 1) : model;
            for (com.fasterxml.jackson.databind.JsonNode n : root.path("data")) {
                String id = n.path("id").asText();
                long ctx = n.hasNonNull("context_length") ? n.get("context_length").asLong()
                        : n.path("context_window").asLong(0);
                if (ctx <= 0) {
                    continue;
                }
                if (model.equals(id)) {
                    exact = ctx;
                } else if (!shortName.equals(model) && (id.endsWith("/" + shortName) || id.equals(shortName))) {
                    suffixHits.add(ctx);
                }
            }
            if (exact != null) {
                return exact;
            }
            return suffixHits.size() == 1 ? suffixHits.get(0) : null;
        } catch (Exception e) {
            log.debug("端点 /models 探测失败: {} {}", url, e.getMessage());
            return null;
        }
    }
}
