package top.dddpeter.himate.model;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模型厂商预设注册表：按 protocol+baseUrl 推导提供商显示名与品牌色。
 *
 * <p>迁移（存量档案按指纹自动建提供商）与运行时 find-or-create 共用，保证同名同色一致。
 * 识别顺序：host 精确/后缀命中 → 协议内置（hqai/demo）→ baseUrl 二级域名 capitalized → 协议默认。
 * 色值识别不出时按名称 hash 从调色板取（确定性，无随机数）。
 */
public final class ProviderPresets {

    private ProviderPresets() {
    }

    /** host 关键字 → [显示名, 品牌色]（contains 匹配，按放入顺序先命中先用）。 */
    private static final Map<String, List<String>> HOST_PRESETS = new LinkedHashMap<>();

    static {
        HOST_PRESETS.put("api.deepseek.com", List.of("DeepSeek", "#4D6BFE"));
        HOST_PRESETS.put("api.openai.com", List.of("OpenAI", "#10A37F"));
        HOST_PRESETS.put("api.anthropic.com", List.of("Anthropic", "#D97757"));
        HOST_PRESETS.put("api.moonshot", List.of("Kimi", "#16B0A1"));
        HOST_PRESETS.put("dashscope.aliyuncs.com", List.of("通义千问", "#615CED"));
        HOST_PRESETS.put("open.bigmodel.cn", List.of("智谱", "#3859FF"));
        HOST_PRESETS.put("ark.volces.com", List.of("豆包", "#1664FF"));
        HOST_PRESETS.put("api.siliconflow.cn", List.of("硅基流动", "#7C3AED"));
        HOST_PRESETS.put("api.minimax", List.of("MiniMax", "#F03C5C"));
        HOST_PRESETS.put("openrouter.ai", List.of("OpenRouter", "#6467F2"));
        HOST_PRESETS.put("api.x.ai", List.of("xAI", "#1A1A1A"));
        HOST_PRESETS.put("generativelanguage.googleapis.com", List.of("Gemini", "#8E75B2"));
        HOST_PRESETS.put("api.mistral.ai", List.of("Mistral", "#FF7000"));
        HOST_PRESETS.put("api.groq.com", List.of("Groq", "#F55036"));
        HOST_PRESETS.put("hqai-gw", List.of("HQAI 网关", "#0891B2"));
        HOST_PRESETS.put("localhost", List.of("本地端点", "#8A8F98"));
        HOST_PRESETS.put("127.0.0.1", List.of("本地端点", "#8A8F98"));
    }

    /** 协议默认（host 未命中时的兜底显示名）。 */
    private static final Map<String, String> PROTOCOL_LABEL = Map.of(
            ModelProfile.PROTOCOL_OPENAI, "OpenAI 兼容",
            ModelProfile.PROTOCOL_ANTHROPIC, "Anthropic",
            ModelProfile.PROTOCOL_HQAI, "HQAI 网关",
            ModelProfile.PROTOCOL_DEMO, "演示端点");

    /** 兜底调色板（名称 hash 取色，确定性）。 */
    private static final String[] PALETTE = {
            "#4D6BFE", "#10A37F", "#D97757", "#615CED", "#3859FF", "#7C3AED",
            "#F03C5C", "#FF7000", "#16B0A1", "#6467F2", "#8E75B2", "#8A8F98"};

    /** 推导提供商显示名。优先级：host 命中注册表 → baseUrl 二级域名 capitalized → 协议内置名。 */
    public static String resolveName(String protocol, String baseUrl) {
        List<String> preset = hostPreset(baseUrl);
        if (preset != null) {
            return preset.get(0);
        }
        String host = hostOf(baseUrl);
        if (host != null && !isIp(host)) {
            return capitalize(secondLevel(host));
        }
        if (protocol != null) {
            String label = PROTOCOL_LABEL.get(protocol.toLowerCase());
            if (label != null) {
                return label;
            }
        }
        return "自定义提供商";
    }

    private static boolean isIp(String host) {
        return host.matches("\\d{1,3}(\\.\\d{1,3}){3}");
    }

    /** 推导品牌色（徽章圆点）。 */
    public static String resolveColor(String protocol, String baseUrl, String name) {
        List<String> preset = hostPreset(baseUrl);
        if (preset != null) {
            return preset.get(1);
        }
        String key = name != null && !name.isBlank() ? name : String.valueOf(protocol);
        int idx = Math.floorMod(key.hashCode(), PALETTE.length);
        return PALETTE[idx];
    }

    /** host 关键字命中预设（大小写不敏感）。 */
    private static List<String> hostPreset(String baseUrl) {
        String host = hostOf(baseUrl);
        if (host == null) {
            return null;
        }
        String lower = host.toLowerCase();
        for (Map.Entry<String, List<String>> e : HOST_PRESETS.entrySet()) {
            if (lower.contains(e.getKey())) {
                return e.getValue();
            }
        }
        return null;
    }

    /** 从 baseUrl 提取 host（无协议头也兼容）；解析不出返回 null。 */
    private static String hostOf(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return null;
        }
        String s = baseUrl.trim();
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            s = s.substring(scheme + 3);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        int colon = s.indexOf(':');
        if (colon >= 0) {
            s = s.substring(0, colon);
        }
        s = s.trim();
        return s.isEmpty() ? null : s;
    }

    /** 二级域名（含 ccTLD 双后缀如 .com.cn 的简单处理）。 */
    private static String secondLevel(String host) {
        String[] parts = host.split("\\.");
        if (parts.length <= 2) {
            return parts[0];
        }
        // 兜住 .com.cn / .org.cn 这类双后缀
        if (parts.length >= 3 && (parts[parts.length - 1].equals("cn") || parts[parts.length - 1].equals("uk"))
                && (parts[parts.length - 2].equals("com") || parts[parts.length - 2].equals("org")
                || parts[parts.length - 2].equals("net") || parts[parts.length - 2].equals("gov"))) {
            return parts[parts.length - 3];
        }
        return parts[parts.length - 2];
    }

    private static String capitalize(String s) {
        if (s == null || s.isEmpty()) {
            return s;
        }
        char c = s.charAt(0);
        if (Character.isUpperCase(c)) {
            return s;
        }
        return Character.toUpperCase(c) + s.substring(1);
    }
}
