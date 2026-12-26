package top.dddpeter.himate.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.SessionMetaStore;

/**
 * Agent 参数运行时设置（PLAN-MEDIA-UI R3）：设置 → 运行环境的「Agent 参数」分组。
 *
 * <p>四档温度（chat/research/docqa/classify）+ 研究搜索预算，存 SQLite {@code app_config}，
 * yml/env（{@code agent.profiles.*.temperature}、{@code agent.research.max-searches}）
 * 只作首次默认值。改完下一轮对话/下一轮研究即生效：
 * {@link AiConfig#temperatureOf} 与 {@code GuardedSearchTool} 每次构建请求时读取。
 */
@Component
public class AgentTuningSettings {

    private static final Logger log = LoggerFactory.getLogger(AgentTuningSettings.class);

    public static final String KEY_TEMP_CHAT = "agent.profile.temperature.chat";
    public static final String KEY_TEMP_RESEARCH = "agent.profile.temperature.research";
    public static final String KEY_TEMP_DOCQA = "agent.profile.temperature.docqa";
    public static final String KEY_TEMP_CLASSIFY = "agent.profile.temperature.classify";
    /** 意图分类轻量模型档案 id（db 键；空 = 走 default 档案——治 60k prefill 拖慢首 token）。 */
    public static final String KEY_CLASSIFY_PROFILE_ID = "agent.classify.profile-id";
    /** loadImage 读图用的视觉模型档案 id（db 键；空 = 跟随当前会话模型）。 */
    public static final String KEY_VISION_PROFILE_ID = "agent.vision.profile-id";
    public static final String KEY_RESEARCH_MAX_SEARCHES = "agent.research.max-searches";
    public static final String KEY_TOOL_CHAT_ROUND_TRIPS = "agent.tool.chat-round-trips";
    public static final String KEY_TOOL_RESEARCH_ROUND_TRIPS = "agent.tool.research-round-trips";
    public static final String KEY_TOOL_AUTO_RESUME = "agent.tool.auto-resume";
    /**
     * 默认推理强度（db 键）。会话级选择优先于此值；db 无记录（出厂/全新实例）兜底 low，
     * 显式清除（空串记录）才是「不设置走上游默认」。
     */
    public static final String KEY_DEFAULT_REASONING_EFFORT = "agent.default.reasoning-effort";
    /** 意图分类器推理强度（db 键；空 = 不设置，走模型默认）。分类只需一个意图标签，不需思考链。 */
    public static final String KEY_CLASSIFY_REASONING_EFFORT = "agent.classify.reasoning-effort";
    /** 采样惩罚：frequency penalty（db 键；空 = 不设置不透传）。OpenAI 协议兼容接口有效。 */
    public static final String KEY_SAMPLING_FREQUENCY = "agent.profile.sampling.frequency-penalty";
    /** 采样惩罚：presence penalty（db 键；空 = 不设置不透传）。OpenAI 协议兼容接口有效。 */
    public static final String KEY_SAMPLING_PRESENCE = "agent.profile.sampling.presence-penalty";

    private final SessionMetaStore store;
    /** yml/env 首次默认值（profile → temperature）。 */
    private final java.util.Map<String, Double> envTemperatures = new java.util.HashMap<>();
    private final int envResearchMaxSearches;
    private final int envChatRoundTrips;
    private final int envResearchRoundTrips;
    private final boolean envAutoResume;

    /** db 期望值；null = 界面从未设置。volatile：保存线程写、请求线程读。 */
    private volatile Double tempChat;
    private volatile Double tempResearch;
    private volatile Double tempDocqa;
    private volatile Double tempClassify;
    private volatile Integer researchMaxSearches;
    private volatile Integer chatRoundTrips;
    private volatile Integer researchRoundTrips;
    private volatile Boolean autoResume;
    /** db 值；null = 未设置不透传（走上游默认）。volatile：设置页写、模型构建线程读。 */
    private volatile Double samplingFrequency;
    private volatile Double samplingPresence;

    public AgentTuningSettings(SessionMetaStore store,
                               @Value("${agent.profiles.chat.temperature:0.5}") double envChat,
                               @Value("${agent.profiles.research.temperature:0.2}") double envResearch,
                               @Value("${agent.profiles.docqa.temperature:0.2}") double envDocqa,
                               @Value("${agent.profiles.classify.temperature:0.0}") double envClassify,
                               @Value("${agent.research.max-searches:8}") int envMaxSearches,
                               @Value("${agent.tool.chat-round-trips:200}") int envChatRoundTrips,
                               @Value("${agent.tool.research-round-trips:300}") int envResearchRoundTrips,
                               @Value("${agent.tool.auto-resume:true}") boolean envAutoResume) {
        // 构造器初始化 db 现值（启动时读一次；设置页保存经 saveClassifyProfileId 同步内存）
        this.classifyProfileId = normalizeProfileId(store.getConfig(KEY_CLASSIFY_PROFILE_ID));
        this.visionProfileId = normalizeProfileId(store.getConfig(KEY_VISION_PROFILE_ID));
        this.store = store;
        this.envTemperatures.put("chat", envChat);
        this.envTemperatures.put("research", envResearch);
        this.envTemperatures.put("docqa", envDocqa);
        this.envTemperatures.put("classify", envClassify);
        this.envResearchMaxSearches = envMaxSearches;
        this.envChatRoundTrips = envChatRoundTrips;
        this.envResearchRoundTrips = envResearchRoundTrips;
        this.envAutoResume = envAutoResume;
        this.tempChat = parseDouble(store.getConfig(KEY_TEMP_CHAT), 0.0, 2.0);
        this.tempResearch = parseDouble(store.getConfig(KEY_TEMP_RESEARCH), 0.0, 2.0);
        this.tempDocqa = parseDouble(store.getConfig(KEY_TEMP_DOCQA), 0.0, 2.0);
        this.tempClassify = parseDouble(store.getConfig(KEY_TEMP_CLASSIFY), 0.0, 2.0);
        this.researchMaxSearches = parseInt(store.getConfig(KEY_RESEARCH_MAX_SEARCHES), 1, 50);
        this.chatRoundTrips = parseInt(store.getConfig(KEY_TOOL_CHAT_ROUND_TRIPS), 1, 999);
        this.researchRoundTrips = parseInt(store.getConfig(KEY_TOOL_RESEARCH_ROUND_TRIPS), 1, 999);
        this.scoutRoundTrips = parseInt(store.getConfig(KEY_TOOL_SCOUT_ROUND_TRIPS), 1, 999);
        this.scoutMaxConcurrent = parseInt(store.getConfig(KEY_SCOUT_MAX_CONCURRENT), 1, 16);
        this.scoutTimeoutSeconds = parseInt(store.getConfig(KEY_SCOUT_TIMEOUT_SECONDS), 10, 3600);
        this.workerRoundTrips = parseInt(store.getConfig(KEY_TOOL_WORKER_ROUND_TRIPS), 1, 999);
        this.workerMaxConcurrent = parseInt(store.getConfig(KEY_WORKER_MAX_CONCURRENT), 1, 16);
        this.workerTimeoutSeconds = parseInt(store.getConfig(KEY_WORKER_TIMEOUT_SECONDS), 10, 3600);
        this.toolTimeoutMs = parseInt(store.getConfig(KEY_TOOL_TIMEOUT_MS), 1000, 3_600_000);
        this.llmStreamIdleTimeoutMs = parseInt(store.getConfig(KEY_LLM_STREAM_IDLE_TIMEOUT_MS), -1, 3_600_000);
        String rawAutoResume = store.getConfig(KEY_TOOL_AUTO_RESUME);
        this.autoResume = rawAutoResume == null || rawAutoResume.isBlank() ? null
                : Boolean.parseBoolean(rawAutoResume.strip());
        this.planAutoFirst = parseBool(store.getConfig(KEY_PLAN_AUTO_PLAN_FIRST));
        this.planRequireApproval = parseBool(store.getConfig(KEY_PLAN_REQUIRE_APPROVAL));
        this.planCompletionGate = parseBool(store.getConfig(KEY_PLAN_COMPLETION_GATE));
        this.planGateMaxContinuations = parseInt(store.getConfig(KEY_PLAN_GATE_MAX_CONTINUATIONS), 0, 20);
        this.todoMaxInProgress = parseInt(store.getConfig(KEY_TODO_MAX_IN_PROGRESS), 1, 16);
        this.llmTransientRetries = parseInt(store.getConfig(KEY_LLM_TRANSIENT_RETRIES), 0, 10);
        Integer backoffMax = parseInt(store.getConfig(KEY_LLM_BACKOFF_MAX_MS), 500, 600_000);
        this.llmBackoffMaxMs = backoffMax == null ? null : backoffMax.longValue();
        this.samplingFrequency = parseSampling(store.getConfig(KEY_SAMPLING_FREQUENCY));
        this.samplingPresence = parseSampling(store.getConfig(KEY_SAMPLING_PRESENCE));
        String rawEffort = store.getConfig(KEY_DEFAULT_REASONING_EFFORT);
        if (rawEffort == null) {
            // 出厂兜底：db 无记录（全新实例）默认 low；显式清除落空串记录，重启后不会被兜底覆盖
            this.defaultReasoningEffort = "low";
        } else {
            this.defaultReasoningEffort = rawEffort.isBlank() ? null
                    : top.dddpeter.himate.llm.ReasoningEffort.sanitize(rawEffort);
        }
        String rawClassifyEffort = store.getConfig(KEY_CLASSIFY_REASONING_EFFORT);
        // 出厂兜底 low：分类是单轮小请求，此前 db 无记录时不带 effort → 走模型默认强度，
        // 每回合首 token 前都多烧一轮 reasoning。显式清除落空串记录，重启后仍为 null
        // （不被兜底覆盖），与 defaultReasoningEffort 同口径
        this.classifyReasoningEffort = rawClassifyEffort == null ? "low"
                : rawClassifyEffort.isBlank() ? null
                : top.dddpeter.himate.llm.ReasoningEffort.sanitize(rawClassifyEffort);
        log.info("Agent 参数: 温度 chat={} research={} docqa={} classify={} 研究预算={} 轮数 chat={} research={}"
                + "自动续跑={}（db 优先，env 兜底）",
                temperatureOf("chat"), temperatureOf("research"), temperatureOf("docqa"),
                temperatureOf("classify"), researchMaxSearchesOrDefault(),
                roundTripsFor("chat"), roundTripsFor("research"), autoResumeEnabled());
    }

    /** 按链路读温度（chat/research/docqa/classify；未知档回退 chat 值）。 */
    public double temperatureOf(String profile) {
        Double v = switch (profile == null ? "" : profile) {
            case "chat" -> tempChat;
            case "research" -> tempResearch;
            case "docqa" -> tempDocqa;
            case "classify" -> tempClassify;
            default -> null;
        };
        if (v != null) {
            return v;
        }
        return envTemperatures.getOrDefault(profile, 0.5);
    }

    /** 各档是否在 db 中设置过（来源标注用）。 */
    public boolean dbTemperatureSet(String profile) {
        return switch (profile == null ? "" : profile) {
            case "chat" -> tempChat != null;
            case "research" -> tempResearch != null;
            case "docqa" -> tempDocqa != null;
            case "classify" -> tempClassify != null;
            default -> false;
        };
    }

    /** 研究搜索预算（每会话上限）。 */
    public int researchMaxSearchesOrDefault() {
        Integer v = researchMaxSearches;
        return v != null ? v : envResearchMaxSearches;
    }

    public boolean dbResearchMaxSearchesSet() {
        return researchMaxSearches != null;
    }

    /** 保存某档温度（0.0-2.0；非法值抛 IllegalArgumentException）。先落库后改内存，落库失败内存保持旧值。 */
    public void saveTemperature(String profile, double value) {
        if (value < 0.0 || value > 2.0) {
            throw new IllegalArgumentException("温度须为 0.0-2.0");
        }
        String key = switch (profile == null ? "" : profile) {
            case "chat" -> KEY_TEMP_CHAT;
            case "research" -> KEY_TEMP_RESEARCH;
            case "docqa" -> KEY_TEMP_DOCQA;
            case "classify" -> KEY_TEMP_CLASSIFY;
            default -> throw new IllegalArgumentException("未知温度档：" + profile);
        };
        persist(key, String.valueOf(value));
        String p = profile == null ? "" : profile;
        if ("chat".equals(p)) {
            tempChat = value;
        } else if ("research".equals(p)) {
            tempResearch = value;
        } else if ("docqa".equals(p)) {
            tempDocqa = value;
        } else if ("classify".equals(p)) {
            tempClassify = value;
        }
    }

    /** 保存研究搜索预算（1-50）。先落库后改内存。 */
    public void saveResearchMaxSearches(int value) {
        if (value < 1 || value > 50) {
            throw new IllegalArgumentException("研究预算须为 1-50 的整数");
        }
        persist(KEY_RESEARCH_MAX_SEARCHES, String.valueOf(value));
        researchMaxSearches = value;
    }

    // ==================== 工具轮数预算 + 自动续跑（PLAN-LONG-TASK） ====================

    /**
     * 按链路取工具轮数预算（chat/research；其他值按 chat）。
     * 这是 assistant 构建期参数——改值后需 {@code AssistantRegistry.invalidateAllProfiles()}
     * 才对缓存的 assistant 生效；温度/搜索预算类是请求期读取，无此要求。
     */
    public int roundTripsFor(String family) {
        if ("scout".equalsIgnoreCase(family)) {
            return roundTripsForScout();
        }
        if ("worker".equalsIgnoreCase(family)) {
            return roundTripsForWorker();
        }
        if ("research".equalsIgnoreCase(family)) {
            Integer v = researchRoundTrips;
            return v != null ? v : envResearchRoundTrips;
        }
        Integer v = chatRoundTrips;
        return v != null ? v : envChatRoundTrips;
    }

    public boolean dbRoundTripsSet(String family) {
        return "research".equalsIgnoreCase(family) ? researchRoundTrips != null : chatRoundTrips != null;
    }

    /** 预算耗尽后是否自动补发「继续」分段续跑（前端行为开关）。 */
    public boolean autoResumeEnabled() {
        Boolean v = autoResume;
        return v != null ? v : envAutoResume;
    }

    public boolean dbAutoResumeSet() {
        return autoResume != null;
    }

    // ==================== Scout 子智能体（PLAN-SUBAGENT-MVP） ====================

    /** scout 工具轮数预算（db 键；空 = 用默认 40）。 */
    public static final String KEY_TOOL_SCOUT_ROUND_TRIPS = "agent.tool.scout-round-trips";
    /** scout 并发上限（db 键；空 = 用默认 4）。 */
    public static final String KEY_SCOUT_MAX_CONCURRENT = "agent.scout.max-concurrent";
    /** scout 单路超时秒（db 键；空 = 用默认 180）。 */
    public static final String KEY_SCOUT_TIMEOUT_SECONDS = "agent.scout.timeout-seconds";
    /** 可写子代理并发上限（db 键；空 = 用默认 3）。 */
    public static final String KEY_WORKER_MAX_CONCURRENT = "agent.worker.max-concurrent";
    /** 可写子代理单路超时秒（db 键；空 = 用默认 500）。 */
    public static final String KEY_WORKER_TIMEOUT_SECONDS = "agent.worker.timeout-seconds";
    /** 可写子代理工具轮数预算（db 键；空 = 用默认 60）。 */
    public static final String KEY_TOOL_WORKER_ROUND_TRIPS = "agent.tool.worker-round-trips";
    /** LLM 流式读空闲阈值毫秒（db 键；空 = 默认 90000，≤0 关闭看门狗）。 */
    public static final String KEY_LLM_STREAM_IDLE_TIMEOUT_MS = "agent.llm.stream-idle-timeout-ms";

    private volatile Integer scoutRoundTrips;
    private volatile Integer scoutMaxConcurrent;
    private volatile Integer scoutTimeoutSeconds;
    private volatile Integer workerMaxConcurrent;
    private volatile Integer workerTimeoutSeconds;
    private volatile Integer workerRoundTrips;
    private volatile Integer toolTimeoutMs;
    private volatile Integer llmStreamIdleTimeoutMs;

    /** scout 工具轮数预算：独立于主链路（侦察任务窄而深，40 轮足够）。 */
    public int roundTripsForScout() {
        Integer v = scoutRoundTrips;
        return v != null ? v : 40;
    }

    public int scoutMaxConcurrentOrDefault() {
        Integer v = scoutMaxConcurrent;
        return v != null ? Math.max(1, v) : 4;
    }

    public int scoutTimeoutSecondsOrDefault() {
        Integer v = scoutTimeoutSeconds;
        return v != null ? Math.max(10, v) : 180;
    }

    // ==================== 可写子代理（PLAN-WRITABLE-SUBAGENT） ====================

    /**
     * 可写子代理并发上限（db 可配；默认 3）。
     *
     * <p>与只读档分开计数：可写档并发改文件/跑命令，风险比只读侦察高一档，
     * 且两者不该互相挤占执行位（可写任务排队时仍应能派只读侦察）。
     */
    public int workerMaxConcurrentOrDefault() {
        Integer v = workerMaxConcurrent;
        return v != null ? Math.max(1, v) : 3;
    }

    /**
     * 可写子代理单路超时秒（db 可配；默认 500）。
     *
     * <p>比只读档（180s）宽：可写档典型动作是「改代码 + 跑构建/测试」，
     * 180s 常常不够跑完一次全量构建就被砍，产出半截报告反而更坑。
     */
    public int workerTimeoutSecondsOrDefault() {
        Integer v = workerTimeoutSeconds;
        return v != null ? Math.max(10, v) : 500;
    }

    /** 可写子代理工具轮数预算（独立于主链路；默认 60——比只读档宽，任务本身更碎）。 */
    public int roundTripsForWorker() {
        Integer v = workerRoundTrips;
        return v != null ? v : 60;
    }

    /** 工具级超时毫秒（db 键 agent.tool.timeout-ms；空 = 默认 120000）。 */
    public static final String KEY_TOOL_TIMEOUT_MS = "agent.tool.timeout-ms";

    public int toolTimeoutMsOrDefault() {
        Integer v = toolTimeoutMs;
        return v != null ? Math.max(1000, v) : 120_000;
    }

    /** LLM 流式读空闲阈值毫秒（db 键 agent.llm.stream-idle-timeout-ms；空 = 默认 90000，≤0 关闭看门狗）。 */
    public long llmStreamIdleTimeoutMsOrDefault() {
        Integer v = llmStreamIdleTimeoutMs;
        return v != null ? v : 90_000L;
    }

    /**
     * 子代理派生类工具的超时覆盖（毫秒，按工具名）。
     *
     * <p>为什么需要：全局工具超时默认 120s，而子代理工具内部自带更长的单路预算
     * （可写档 500s、只读档 180s）。外层包装若比内层短，子代理的预算根本用不到——
     * 表现为「派子代理必超时」，且内层任务其实还在跑，白烧钱。
     * 因此外层必须 ≥ 内层：可写档给 500s+余量，只读档给 180s+余量。
     */
    public java.util.Map<String, Long> subagentToolTimeoutOverrides() {
        long writable = (workerTimeoutSecondsOrDefault() + 60L) * 1000L;
        long readonly = (scoutTimeoutSecondsOrDefault() + 60L) * 1000L;
        return java.util.Map.of(
                "spawnWritableAgent", writable,
                "spawnReadonlyAgent", readonly,
                "Task", writable);
    }

    /**
     * 内置工具的内层超时预算（毫秒，按工具名）——外层包装必须 ≥ 本值。
     *
     * <p>内层预算来源：
     * <ul>
     *   <li>shell 家族：运行时可配的单次执行上限（{@code ShellSettings.maxTimeoutSeconds()}），
     *       由调用方以动态解析器注入（这里只声明工具名清单）；</li>
     *   <li>gitPush：推送自身预算 300s（实测走代理时 120s 不够）。</li>
     * </ul>
     *
     * <p>外层 <b>小于</b> 内层时，外层先把调用掐断、内层预算形同虚设，
     * 被强杀的前台进程还会继续跑成孤儿（2026-12-26 实机事故）。
     */
    public static final java.util.Set<String> SHELL_FAMILY_TOOLS = java.util.Set.of(
            "executeCommand", "executeCommandBackground", "checkJob");

    /** gitPush 内层预算（秒）：与 {@code GitTools.PUSH_TIMEOUT_SECONDS} 同口径。 */
    public static final int GIT_PUSH_TIMEOUT_SECONDS = 300;

    /**
     * 内置工具的静态超时覆盖（毫秒，按工具名）：gitPush 给 300s+余量。
     *
     * <p>shell 家族不在此表——它们的上限运行时可配，由动态解析器实时求值。
     */
    public java.util.Map<String, Long> builtinToolTimeoutOverrides() {
        long push = (GIT_PUSH_TIMEOUT_SECONDS + 60L) * 1000L;
        return java.util.Map.of("gitPush", push);
    }

    /**
     * 合并后的超时覆盖表（静态子代理覆盖 + 内置工具覆盖）。
     *
     * <p>供 {@code AssistantRegistry} 装配 provider 时使用——原先只传子代理覆盖表，
     * gitPush 这类「内层预算 > 全局值」的工具仍被外层 120s 掐断。
     */
    public java.util.Map<String, Long> mergedToolTimeoutOverrides() {
        java.util.Map<String, Long> merged = new java.util.HashMap<>(subagentToolTimeoutOverrides());
        merged.putAll(builtinToolTimeoutOverrides());
        return java.util.Map.copyOf(merged);
    }

    // ==================== 采样惩罚（frequency/presence penalty，pi/agentscope 同款采样预防） ====================

    /** frequency penalty（-2.0~2.0；null = 未设置不透传，走上游默认）。模型构建期读取。 */
    public Double frequencyPenaltyOrNull() {
        return samplingFrequency;
    }

    /** presence penalty（-2.0~2.0；null = 未设置不透传，走上游默认）。模型构建期读取。 */
    public Double presencePenaltyOrNull() {
        return samplingPresence;
    }

    public boolean dbSamplingPenaltySet(String kind) {
        return "frequency".equalsIgnoreCase(kind) ? samplingFrequency != null : samplingPresence != null;
    }

    /**
     * 保存采样惩罚（kind：frequency/presence）。value 为 null/空串 = 显式清除（落空串记录，
     * 不透传）；数值须在 -2.0~2.0。先落库后改内存。改后需 AssistantRegistry.invalidateAllProfiles()
     * 才对缓存的 assistant 生效（这是 assistant 构建期参数，非请求期）。
     */
    public void saveSamplingPenalty(String kind, Double value) {
        String key = switch (kind == null ? "" : kind.toLowerCase()) {
            case "frequency" -> KEY_SAMPLING_FREQUENCY;
            case "presence" -> KEY_SAMPLING_PRESENCE;
            default -> throw new IllegalArgumentException("未知采样惩罚类型：" + kind);
        };
        if (value == null) {
            persist(key, "");
            if ("frequency".equalsIgnoreCase(kind)) {
                samplingFrequency = null;
            } else {
                samplingPresence = null;
            }
            return;
        }
        if (value < -2.0 || value > 2.0) {
            throw new IllegalArgumentException("采样惩罚须为 -2.0~2.0");
        }
        persist(key, String.valueOf(value));
        if ("frequency".equalsIgnoreCase(kind)) {
            samplingFrequency = value;
        } else {
            samplingPresence = value;
        }
    }

    /** db 采样惩罚值解析：null/空白 → null；越界（手改库/旧版本写入）视为未设置。 */
    private static Double parseSampling(String raw) {
        Double v = parseDouble(raw, -2.0, 2.0);
        return v;
    }

    /** 意图分类模型档案 id（db 可配；null/空 = default 档案）。volatile：设置页写、分类线程读。 */
    private volatile String classifyProfileId;

    /** 默认推理强度（db 可配；无记录出厂兜底 low，显式清除=null 不设置）。volatile：设置页写、请求线程读。 */
    private volatile String defaultReasoningEffort;

    /** 意图分类器推理强度（db 可配；null/空 = 不设置）。volatile：设置页写、分类器构建时读。 */
    private volatile String classifyReasoningEffort;

    /** loadImage 读图模型档案 id（db 可配；null/空 = 跟随当前会话模型）。volatile：设置页写、工具线程读。 */
    private volatile String visionProfileId;

    public String visionProfileIdOrDefault() {
        String v = visionProfileId;
        return v != null && !v.isBlank() ? v : "";
    }

    public void saveVisionProfileId(String value) {
        String v = value == null ? "" : value.strip();
        if (v.isEmpty()) {
            persist(KEY_VISION_PROFILE_ID, "");
            visionProfileId = null;
            return;
        }
        persist(KEY_VISION_PROFILE_ID, v);
        visionProfileId = v;
    }

    /**
     * 默认推理强度（全局兜底）：会话级未显式选择时用它；空串 = 不设置，走上游默认；
     * db 无记录时出厂兜底 low（见构造器）。
     *
     * <p>实测依据（3425 网关 group/never-stuck，同一 prompt）：unset 105 reasoning_tokens、
     * minimal 21、low 18、high 63、medium 114——medium 比不设更费，low/minimal 才真省。
     */
    public String defaultReasoningEffortOrEmpty() {
        String v = defaultReasoningEffort;
        return v != null && !v.isBlank() ? v : "";
    }

    /** 保存默认推理强度（空串=显式清除落空串记录，不回落出厂兜底；非法档位抛 IllegalArgumentException）。先落库后改内存。 */
    public void saveDefaultReasoningEffort(String value) {
        String v = value == null ? "" : value.strip();
        if (!v.isEmpty() && !top.dddpeter.himate.llm.ReasoningEffort.isAllowed(v)) {
            throw new IllegalArgumentException("推理强度档位非法：" + v);
        }
        persist(KEY_DEFAULT_REASONING_EFFORT, v);
        defaultReasoningEffort = v.isEmpty() ? null : v;
    }

    /**
     * 意图分类器推理强度：分类只需输出一个意图标签，不需要思考链。
     *
     * <p>实测（3425 网关 group/never-stuck，同一 prompt）：unset 105 reasoning_tokens、
     * none 57、low 6、minimal 22、medium 114——medium 比不设更费。空串 = 不设置。
     */
    public String classifyReasoningEffortOrEmpty() {
        String v = classifyReasoningEffort;
        return v != null && !v.isBlank() ? v : "";
    }

    /** 保存意图分类器推理强度（空串=清除回不设置；非法档位抛 IllegalArgumentException）。 */
    public void saveClassifyReasoningEffort(String value) {
        String v = value == null ? "" : value.strip().toLowerCase();
        if (!v.isEmpty() && !top.dddpeter.himate.llm.ReasoningEffort.isAllowed(v)) {
            throw new IllegalArgumentException("推理强度档位非法：" + v);
        }
        persist(KEY_CLASSIFY_REASONING_EFFORT, v);
        classifyReasoningEffort = v.isEmpty() ? null : v;
    }

    public String classifyProfileIdOrDefault() {
        String v = classifyProfileId;
        return v != null && !v.isBlank() ? v : "";
    }

    /** 保存意图分类模型档案 id（空串=清除，回退 default 档案）。 */
    public void saveClassifyProfileId(String value) {
        String v = value == null ? "" : value.strip();
        if (v.isEmpty()) {
            persist(KEY_CLASSIFY_PROFILE_ID, "");
            classifyProfileId = null;
            return;
        }
        persist(KEY_CLASSIFY_PROFILE_ID, v);
        classifyProfileId = v;
    }

    /** 保存某链路的工具轮数预算（1-999，配合自动续跑分段=实质不设限，仍留兜底防无限循环）。先落库后改内存。改后调用方需 invalidateAllProfiles。 */
    public void saveRoundTrips(String family, int value) {
        if (value < 1 || value > 999) {
            throw new IllegalArgumentException("工具轮数预算须为 1-999 的整数");
        }
        if ("research".equalsIgnoreCase(family)) {
            persist(KEY_TOOL_RESEARCH_ROUND_TRIPS, String.valueOf(value));
            researchRoundTrips = value;
            return;
        }
        if ("chat".equalsIgnoreCase(family)) {
            persist(KEY_TOOL_CHAT_ROUND_TRIPS, String.valueOf(value));
            chatRoundTrips = value;
            return;
        }
        throw new IllegalArgumentException("未知链路：" + family);
    }

    // ==================== 自动规划执行（PLAN-AUTO-PLAN-EXECUTE） ====================

    /** 规则判定复杂任务先规划后执行（db 键；空 = 默认开）。 */
    public static final String KEY_PLAN_AUTO_PLAN_FIRST = "agent.plan.auto-plan-first";
    /** 计划提交后需用户确认才执行（db 键；空 = 默认自动放行）。 */
    public static final String KEY_PLAN_REQUIRE_APPROVAL = "agent.plan.require-approval";
    /** 完成闸门：执行阶段清单未完成不收尾、自动续跑（db 键；空 = 默认开）。 */
    public static final String KEY_PLAN_COMPLETION_GATE = "agent.plan.completion-gate";
    /** 每条任务链完成闸门最多续跑段数（db 键；空 = 默认 5，范围 0-20）。 */
    public static final String KEY_PLAN_GATE_MAX_CONTINUATIONS = "agent.plan.gate-max-continuations";
    /** 完成闸门续跑上限的默认值（db 未设置时）。 */
    public static final int DEFAULT_PLAN_GATE_MAX_CONTINUATIONS = 5;

    /** db 值；null = 未设置走默认。volatile：设置页写、请求线程读。 */
    private volatile Boolean planAutoFirst;
    private volatile Boolean planRequireApproval;
    private volatile Boolean planCompletionGate;
    private volatile Integer planGateMaxContinuations;

    /** 是否启用「复杂任务先规划后执行」的规则判定（db 优先，默认开）。 */
    public boolean planAutoFirstEnabled() {
        Boolean v = planAutoFirst;
        return v == null || v;
    }

    /** 计划提交后是否需要用户确认（db 优先，默认自动放行）。 */
    public boolean planRequireApproval() {
        return Boolean.TRUE.equals(planRequireApproval);
    }

    /**
     * 完成闸门是否启用（db 优先，默认开）：执行阶段收尾时清单未完成不收尾、自动续跑一段。
     * 与 auto-resume 开关相互独立——闸门只对走过计划的任务生效，有机械完成判据与续跑上限。
     */
    public boolean planCompletionGateEnabled() {
        Boolean v = planCompletionGate;
        return v == null || v;
    }

    /** 每条任务链完成闸门最多续跑的段数（db 优先，默认 5；0 = 只提示不续跑）。 */
    public int planGateMaxContinuations() {
        Integer v = planGateMaxContinuations;
        return v == null ? DEFAULT_PLAN_GATE_MAX_CONTINUATIONS : v;
    }

    // ==================== 任务清单（PLAN-AUTO-PLAN-EXECUTE T5） ====================

    /** 任务清单同时进行中的条目上限（db 键；空 = 默认 4）。 */
    public static final String KEY_TODO_MAX_IN_PROGRESS = "agent.todo.max-in-progress";
    /** 进行中上限的默认值（db 未设置时）。 */
    public static final int DEFAULT_TODO_MAX_IN_PROGRESS = 4;

    private volatile Integer todoMaxInProgress;

    /**
     * 任务清单同时进行中的条目上限（db 优先，默认 4）。执行阶段把相互独立的条目同批派给子代理时，
     * 这些条目同时在办——上限为 1 会和委派指引自相矛盾。
     */
    public int todoMaxInProgress() {
        Integer v = todoMaxInProgress;
        return v == null ? DEFAULT_TODO_MAX_IN_PROGRESS : v;
    }

    // ==================== LLM 瞬态重试（PLAN-AUTO-PLAN-EXECUTE T6） ====================

    /** 流式请求瞬态故障（超时/断连/5xx/429）的原样重试次数（db 键；空 = 默认 4，范围 0-10）。 */
    public static final String KEY_LLM_TRANSIENT_RETRIES = "agent.llm.transient-retries";
    /** 瞬态重试退避封顶毫秒数（db 键；空 = 默认 30000，范围 500-600000）。 */
    public static final String KEY_LLM_BACKOFF_MAX_MS = "agent.llm.backoff-max-ms";
    /** 瞬态重试次数的默认值：退避 0.5/1/2/4 秒，合计约 7.5 秒。 */
    public static final int DEFAULT_LLM_TRANSIENT_RETRIES = 4;
    /** 退避封顶的默认值（毫秒）。 */
    public static final long DEFAULT_LLM_BACKOFF_MAX_MS = 30_000L;

    private volatile Integer llmTransientRetries;
    private volatile Long llmBackoffMaxMs;

    /** 流式请求瞬态故障的原样重试次数（db 优先，默认 4；0 = 不重试直接透传）。 */
    public int llmTransientRetries() {
        Integer v = llmTransientRetries;
        return v == null ? DEFAULT_LLM_TRANSIENT_RETRIES : v;
    }

    /** 瞬态重试退避封顶（db 优先，默认 30000ms）：指数退避到该值后不再增长，只余抖动。 */
    public long llmBackoffMaxMs() {
        Long v = llmBackoffMaxMs;
        return v == null ? DEFAULT_LLM_BACKOFF_MAX_MS : v;
    }

    /** 保存自动续跑开关。先落库后改内存。 */
    public void saveAutoResume(boolean value) {
        persist(KEY_TOOL_AUTO_RESUME, String.valueOf(value));
        autoResume = value;
    }

    // ==================== 自动规划执行 / 清单 / 重试：设置页保存入口 ====================

    /** 是否在 db 设置过该键（设置页标注「默认 / 已自定义」）。 */
    public boolean dbSet(String key) {
        String raw = store.getConfig(key);
        return raw != null && !raw.isBlank();
    }

    /** 保存布尔型开关（先规划 / 计划需确认 / 完成闸门）。 */
    public void savePlanFlag(String key, boolean value) {
        if (!KEY_PLAN_AUTO_PLAN_FIRST.equals(key) && !KEY_PLAN_REQUIRE_APPROVAL.equals(key)
                && !KEY_PLAN_COMPLETION_GATE.equals(key)) {
            throw new IllegalArgumentException("未知的开关：" + key);
        }
        persist(key, String.valueOf(value));
        if (KEY_PLAN_AUTO_PLAN_FIRST.equals(key)) {
            planAutoFirst = value;
        } else if (KEY_PLAN_REQUIRE_APPROVAL.equals(key)) {
            planRequireApproval = value;
        } else {
            planCompletionGate = value;
        }
    }
    /**
     * 保存整数型参数（闸门续跑上限 / 清单进行中上限 / 重试次数 / 退避封顶）：先校验范围再落库，
     * 越界抛 {@link IllegalArgumentException}（设置页原样提示）。
     */
    public void saveInt(String key, long value) {
        checkInt(key, value);
        persist(key, String.valueOf(value));
        applyInt(key, value);
    }

    /** 把整数值写回内存字段（落库之后调用）。 */
    private void applyInt(String key, Long value) {
        switch (key) {
            case KEY_PLAN_GATE_MAX_CONTINUATIONS:
                planGateMaxContinuations = value == null ? null : value.intValue();
                break;
            case KEY_TODO_MAX_IN_PROGRESS:
                todoMaxInProgress = value == null ? null : value.intValue();
                break;
            case KEY_LLM_TRANSIENT_RETRIES:
                llmTransientRetries = value == null ? null : value.intValue();
                break;
            case KEY_LLM_BACKOFF_MAX_MS:
                llmBackoffMaxMs = value;
                break;
            default:
                break;
        }
    }

    /** 只校验不落库：设置接口在落库前把所有整数项先过一遍，避免改到一半才报越界。 */
    public void checkInt(String key, long value) {
        long[] range = intRange(key);
        if (value < range[0] || value > range[1]) {
            throw new IllegalArgumentException(key + " 须在 " + range[0] + "-" + range[1] + " 之间，收到：" + value);
        }
    }

    /** 清除整数项的自定义值，回到默认（设置页把该项清空时调用）。 */
    public void clearInt(String key) {
        intRange(key); // 未知键同样拒绝
        store.putConfig(key, "");
        applyInt(key, null);
    }

    /** 整数项的合法范围；未知键抛 {@link IllegalArgumentException}。 */
    private static long[] intRange(String key) {
        return switch (key) {
            case KEY_PLAN_GATE_MAX_CONTINUATIONS -> new long[]{0, 20};
            case KEY_TODO_MAX_IN_PROGRESS -> new long[]{1, 16};
            case KEY_LLM_TRANSIENT_RETRIES -> new long[]{0, 10};
            case KEY_LLM_BACKOFF_MAX_MS -> new long[]{500, 600_000};
            default -> throw new IllegalArgumentException("未知的参数：" + key);
        };
    }

    private void persist(String key, String value) {
        store.putConfig(key, value);
        log.info("Agent 参数已保存: {}={}（下一轮对话/研究生效）", key, value);
    }

    /** db 值归一：null/空白 → null（未设置）。 */
    private static String normalizeProfileId(String raw) {
        return raw == null || raw.isBlank() ? null : raw.strip();
    }

    /** 解析 db 值并按保存同款范围钳制：越界（手改库/旧版本写入）视为未设置，回退 env 默认。 */
    private static Double parseDouble(String raw, double min, double max) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            double v = Double.parseDouble(raw.strip());
            return v >= min && v <= max ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** db 布尔值解析：null/空白 → null（未设置）。 */
    private static Boolean parseBool(String raw) {
        return raw == null || raw.isBlank() ? null : Boolean.parseBoolean(raw.strip());
    }

    private static Integer parseInt(String raw, int min, int max) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            int v = Integer.parseInt(raw.strip());
            return v >= min && v <= max ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
