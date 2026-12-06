package top.dddpeter.himate.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.HashMap;
import java.util.Map;

/**
 * 媒体生成配置（类型安全绑定，前缀 {@code media}）。
 *
 * <p>结构示例：
 * <pre>
 * media:
 *   image:
 *     default-provider: sensenova
 *     download-to-local: true
 *   providers:
 *     sensenova:
 *       enabled: true
 *       priority: 10
 *       endpoint: https://token.sensenova.cn/v1/images/generations
 *       api-key: ${SENSENOVA_API_KEY:}
 *       model: sensenova-u1-fast
 *       size: 2752x1536
 * </pre>
 *
 * <p>新增 provider 只需在 {@code media.providers.<name>} 下追加配置块，
 * 并编写对应的 {@code MediaProvider} 实现类，无需改动本类。
 */
@ConfigurationProperties(prefix = "media")
public class MediaProperties {

    /** 图片生成配置。 */
    private Image image = new Image();
    /** 语音合成配置。 */
    private Audio audio = new Audio();
    /** PPT 生成配置。 */
    private Ppt ppt = new Ppt();
    /** 各 provider 的自治配置（key = provider 名）。 */
    private Map<String, Provider> providers = new HashMap<>();

    public Image getImage() {

        return image;

    }

    public void setImage(Image image) {

        this.image = image;

    }


    public Audio getAudio() {

        return audio;

    }

    public void setAudio(Audio audio) {

        this.audio = audio;

    }


    public Ppt getPpt() {

        return ppt;

    }

    public void setPpt(Ppt ppt) {

        this.ppt = ppt;

    }


    public Map<String, Provider> getProviders() {

        return providers;

    }

    public void setProviders(Map<String, Provider> providers) {

        this.providers = providers;

    }


    /** 取指定 provider 的配置，缺失时返回空 Provider（不抛 NPE）。 */
    public Provider provider(String name) {
        return providers.getOrDefault(name, new Provider());
    }

    /** 图片能力配置。 */
    public static class Image {
        /** 默认画图 provider 名（为空时按 priority 选择）。 */
        private String defaultProvider = "";
        /** 是否将远端图片下载到本地持久化（解决临时 URL 过期）。 */
        private boolean downloadToLocal = true;

        public String getDefaultProvider() {

            return defaultProvider;

        }

        public void setDefaultProvider(String defaultProvider) {

            this.defaultProvider = defaultProvider;

        }

        public boolean isDownloadToLocal() {
            return downloadToLocal;
        }

        public void setDownloadToLocal(boolean downloadToLocal) {

            this.downloadToLocal = downloadToLocal;

        }

    }

    /** 语音能力配置。 */
    public static class Audio {
        private String defaultProvider = "";

        public String getDefaultProvider() {

            return defaultProvider;

        }

        public void setDefaultProvider(String defaultProvider) {

            this.defaultProvider = defaultProvider;

        }

    }

    /** PPT 能力配置。 */
    public static class Ppt {
        private String defaultProvider = "";

        public String getDefaultProvider() {

            return defaultProvider;

        }

        public void setDefaultProvider(String defaultProvider) {

            this.defaultProvider = defaultProvider;

        }

    }

    /**
     * 单个 provider 的配置。
     *
     * <p>采用扁平字段 + 通用 {@code params} Map 的混合模式：
     * 常用字段（endpoint/api-key/model）显式声明便于 IDE 提示；
     * 厂商私有参数（如 size、voiceType）放 {@code params}，避免每加一个厂商就改本类。
     */
    public static class Provider {
        /** 是否启用。 */
        private boolean enabled = true;
        /** 选择优先级（数字越小越优先），default-provider 为空时生效。 */
        private int priority = 100;
        /** 服务端点。 */
        private String endpoint = "";
        /** 鉴权密钥。 */
        private String apiKey = "";
        /** 默认模型名。 */
        private String model = "";
        /** 厂商私有参数（size / voiceType 等）。 */
        private Map<String, String> params = new HashMap<>();

        public boolean isEnabled() {

            return enabled;

        }

        public void setEnabled(boolean enabled) {

            this.enabled = enabled;

        }

        public int getPriority() {
            return priority;
        }

        public void setPriority(int priority) {

            this.priority = priority;

        }

        public String getEndpoint() {
            return endpoint;
        }

        public void setEndpoint(String endpoint) {

            this.endpoint = endpoint;

        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {

            this.apiKey = apiKey;

        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {

            this.model = model;

        }

        public Map<String, String> getParams() {
            return params;
        }

        public void setParams(Map<String, String> params) {

            this.params = params;

        }


        /** 读取 params 中的值，缺失返回默认值。 */
        public String param(String key, String defaultValue) {
            String v = params.get(key);
            return v == null || v.isBlank() ? defaultValue : v;
        }
    }
}
