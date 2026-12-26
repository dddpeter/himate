package top.dddpeter.himate.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.dddpeter.himate.config.AgentTuningSettings;
import top.dddpeter.himate.logging.LogDirSettings;
import top.dddpeter.himate.logging.LogbackRelocator;
import top.dddpeter.himate.runtime.RuntimeInfoService;
import top.dddpeter.himate.service.AssistantRegistry;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 运行环境端点：展示进程正在使用的目录/文件，并支持切换日志输出目录。
 *
 * <p>日志目录切换顺序很重要：先校验（{@link LogDirSettings#save} 内含可写探测），
 * 再落库，最后切换 logback appender；切换失败则把库内配置回滚成原目录，
 * 避免出现「库里写着新目录、实际还在写旧目录」的不一致。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class RuntimeController {

    private static final Logger log = LoggerFactory.getLogger(RuntimeController.class);

    private final RuntimeInfoService runtimeInfo;
    private final LogDirSettings logDirSettings;
    private final LogbackRelocator logbackRelocator;
    /** Agent 参数（PLAN-MEDIA-UI R3）：温度分档 + 研究预算 + 工具轮数预算（PLAN-LONG-TASK），界面读写。 */
    private final AgentTuningSettings tuningSettings;
    /** 轮数预算是 assistant 构建期参数：改值后失效全部缓存 assistant，下轮对话按新预算重建。 */
    private final AssistantRegistry registry;
    /** 模型档案目录：意图分类档案 id 保存前校验存在性。 */
    private final top.dddpeter.himate.service.ModelProfileCatalog profileCatalog;
    /** 存储根目录（2026-12-11 设置页热切）：附件/媒体/记忆/消息副本/files 映射的单一事实源。 */
    private final top.dddpeter.himate.tools.StoragePathService storagePaths;
    /** 存储根迁移（后台拷贝 + 切换）。 */
    private final top.dddpeter.himate.tools.StorageMigrationService storageMigration;

    public RuntimeController(RuntimeInfoService runtimeInfo,
                             LogDirSettings logDirSettings,
                             LogbackRelocator logbackRelocator,
                             AgentTuningSettings tuningSettings,
                             AssistantRegistry registry,
                             top.dddpeter.himate.service.ModelProfileCatalog profileCatalog,
                             top.dddpeter.himate.tools.StoragePathService storagePaths,
                             top.dddpeter.himate.tools.StorageMigrationService storageMigration) {
        this.runtimeInfo = runtimeInfo;
        this.logDirSettings = logDirSettings;
        this.logbackRelocator = logbackRelocator;
        this.tuningSettings = tuningSettings;
        this.registry = registry;
        this.profileCatalog = profileCatalog;
        this.storagePaths = storagePaths;
        this.storageMigration = storageMigration;
    }

    // ==================== 存储目录（2026-12-11 设置页热切） ====================

    /** 当前存储根 + 定制状态 + 默认值。 */
    @org.springframework.web.bind.annotation.GetMapping("/runtime/storage-path")
    public Map<String, Object> storagePath() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("current", storagePaths.root().toString());
        out.put("fallback", storagePaths.fallbackPath());
        out.put("customized", storagePaths.customized());
        out.put("migration", storageMigration.status());
        return out;
    }

    /**
     * 直接切换存储根（仅接受空目录；旧目录有数据时前端引导走 migrate）。
     * 切换即时生效：附件/记忆/消息副本/files 映射随 {@code root()} 现场取值。
     */
    @org.springframework.web.bind.annotation.PutMapping("/runtime/storage-path")
    public Map<String, Object> setStoragePath(@RequestBody Map<String, Object> body) {
        String target = String.valueOf(body.getOrDefault("path", "")).trim();
        try {
            // 先做空目录校验再切换：非空目录直接拒绝并引导迁移（避免「已切换但报错」的混乱态）
            Path next = java.nio.file.Paths.get(target.trim()).toAbsolutePath().normalize();
            if (java.nio.file.Files.exists(next)) {
                try (var stream = java.nio.file.Files.list(next)) {
                    if (stream.findAny().isPresent()) {
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("ok", false);
                        out.put("error", "目标目录非空（" + next + "）。要把旧目录数据搬过去请使用「迁移并切换」。");
                        return out;
                    }
                }
            }
            storagePaths.set(target);
            log.info("存储根目录切换（设置页）: {}", storagePaths.root());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("current", storagePaths.root().toString());
            return out;
        } catch (IllegalArgumentException | java.io.IOException e) {
            log.warn("存储根目录切换被拒绝: target={} reason={}", target, e.getMessage());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", false);
            out.put("error", e.getMessage());
            return out;
        }
    }

    /** 恢复默认存储根（yml/env 值；清空 app_config 定制）。 */
    @org.springframework.web.bind.annotation.PostMapping("/runtime/storage-path/reset")
    public Map<String, Object> resetStoragePath() {
        try {
            Path def = storagePaths.resetToDefault();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("current", def.toString());
            return out;
        } catch (IllegalArgumentException e) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", false);
            out.put("error", e.getMessage());
            return out;
        }
    }

    /** 启动迁移：后台把当前根整树拷入目标，完成后自动切换（单飞；RUNNING 中拒绝）。 */
    @org.springframework.web.bind.annotation.PostMapping("/runtime/storage-path/migrate")
    public Map<String, Object> migrateStoragePath(@RequestBody Map<String, Object> body) {
        String target = String.valueOf(body.getOrDefault("path", "")).trim();
        try {
            Map<String, Object> started = storageMigration.start(target);
            Map<String, Object> out = new LinkedHashMap<>(started);
            out.put("ok", true);
            return out;
        } catch (IllegalStateException | IllegalArgumentException e) {
            log.warn("存储迁移启动被拒绝: target={} reason={}", target, e.getMessage());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", false);
            out.put("error", e.getMessage());
            return out;
        }
    }

    /** 迁移进度（设置页轮询）。 */
    @org.springframework.web.bind.annotation.GetMapping("/runtime/storage-path/migration-status")
    public Map<String, Object> migrationStatus() {
        Map<String, Object> out = new LinkedHashMap<>(storageMigration.status());
        out.put("ok", true);
        return out;
    }

    // ==================== Agent 参数（PLAN-MEDIA-UI R3） ====================

    /** Agent 参数：四档温度 + 研究搜索预算 + 工具轮数预算/自动续跑（含来源标注）。 */
    @GetMapping("/runtime/agent-tuning")
    public Map<String, Object> agentTuning() {
        Map<String, Object> temps = new LinkedHashMap<>();
        for (String p : List.of("chat", "research", "docqa", "classify")) {
            temps.put(p, Map.of(
                    "value", tuningSettings.temperatureOf(p),
                    "source", tuningSettings.dbTemperatureSet(p) ? "db" : "default"));
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("temperatures", temps);
        m.put("researchMaxSearches", tuningSettings.researchMaxSearchesOrDefault());
        m.put("researchMaxSearchesSource", tuningSettings.dbResearchMaxSearchesSet() ? "db" : "default");
        m.put("chatRoundTrips", tuningSettings.roundTripsFor("chat"));
        m.put("chatRoundTripsSource", tuningSettings.dbRoundTripsSet("chat") ? "db" : "default");
        m.put("researchRoundTrips", tuningSettings.roundTripsFor("research"));
        m.put("researchRoundTripsSource", tuningSettings.dbRoundTripsSet("research") ? "db" : "default");
        m.put("autoResume", tuningSettings.autoResumeEnabled());
        m.put("autoResumeSource", tuningSettings.dbAutoResumeSet() ? "db" : "default");
        m.put("frequencyPenalty", tuningSettings.frequencyPenaltyOrNull());
        m.put("frequencyPenaltySource", tuningSettings.dbSamplingPenaltySet("frequency") ? "db" : "default");
        m.put("presencePenalty", tuningSettings.presencePenaltyOrNull());
        m.put("presencePenaltySource", tuningSettings.dbSamplingPenaltySet("presence") ? "db" : "default");
        m.put("classifyProfileId", tuningSettings.classifyProfileIdOrDefault());
        m.put("visionProfileId", tuningSettings.visionProfileIdOrDefault());
        m.put("defaultReasoningEffort", tuningSettings.defaultReasoningEffortOrEmpty());
        m.put("classifyReasoningEffort", tuningSettings.classifyReasoningEffortOrEmpty());
        m.putAll(planExecuteTuning());
        return m;
    }

    /**
     * 自动规划执行相关参数（PLAN-AUTO-PLAN-EXECUTE）：值 + 是否在 db 设置过
     * （设置页据此标注「默认 / 已自定义」，与上面各项同口径）。
     */
    private Map<String, Object> planExecuteTuning() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("planAutoFirst", tuningSettings.planAutoFirstEnabled());
        m.put("planAutoFirstSource", source(AgentTuningSettings.KEY_PLAN_AUTO_PLAN_FIRST));
        m.put("planRequireApproval", tuningSettings.planRequireApproval());
        m.put("planRequireApprovalSource", source(AgentTuningSettings.KEY_PLAN_REQUIRE_APPROVAL));
        m.put("planCompletionGate", tuningSettings.planCompletionGateEnabled());
        m.put("planCompletionGateSource", source(AgentTuningSettings.KEY_PLAN_COMPLETION_GATE));
        m.put("planGateMaxContinuations", tuningSettings.planGateMaxContinuations());
        m.put("planGateMaxContinuationsSource",
                source(AgentTuningSettings.KEY_PLAN_GATE_MAX_CONTINUATIONS));
        m.put("todoMaxInProgress", tuningSettings.todoMaxInProgress());
        m.put("todoMaxInProgressSource", source(AgentTuningSettings.KEY_TODO_MAX_IN_PROGRESS));
        m.put("llmTransientRetries", tuningSettings.llmTransientRetries());
        m.put("llmTransientRetriesSource", source(AgentTuningSettings.KEY_LLM_TRANSIENT_RETRIES));
        m.put("llmBackoffMaxMs", tuningSettings.llmBackoffMaxMs());
        m.put("llmBackoffMaxMsSource", source(AgentTuningSettings.KEY_LLM_BACKOFF_MAX_MS));
        return m;
    }

    /** 该项是否在 db 设置过：设置页据此标注「默认 / 已自定义」。 */
    private String source(String key) {
        return tuningSettings.dbSet(key) ? "db" : "default";
    }

    /** 读请求体里的布尔字段；缺省返回 null（表示本次不改）。 */
    private static Boolean boolOf(Map<String, Object> body, String key) {
        if (!body.containsKey(key)) {
            return null;
        }
        Object v = body.get(key);
        return v instanceof Boolean bool ? bool : Boolean.parseBoolean(String.valueOf(v).strip());
    }

    /** 读请求体里的整数字段；缺省或显式置空返回 null（表示本次不改，沿用默认）。 */
    private static Long longOf(Map<String, Object> body, String key) {
        if (!body.containsKey(key) || body.get(key) == null || String.valueOf(body.get(key)).isBlank()) {
            return null;
        }
        Object v = body.get(key);
        return v instanceof Number num ? num.longValue() : Long.parseLong(String.valueOf(v).strip());
    }

    /** 保存 Agent 参数（全量校验再落库，保证原子性）。 */
    @PutMapping("/runtime/agent-tuning")
    public Map<String, Object> putAgentTuning(@RequestBody Map<String, Object> body) {
        try {
            // ===== 阶段一：全量解析校验（任何一个失败 → 不落库 → catch 返回 ok=false） =====
            java.util.List<Map.Entry<String, Double>> tempsToSave = new java.util.ArrayList<>();
            if (body.get("temperatures") instanceof Map<?, ?> temps) {
                for (Map.Entry<?, ?> e : temps.entrySet()) {
                    if (e.getKey() == null || e.getValue() == null) {
                        continue;
                    }
                    double v = e.getValue() instanceof Number n ? n.doubleValue()
                            : Double.parseDouble(String.valueOf(e.getValue()).strip());
                    tempsToSave.add(Map.entry(String.valueOf(e.getKey()), v));
                }
            }
            int researchMax = Integer.MIN_VALUE;
            boolean hasResearchMax = body.containsKey("researchMaxSearches");
            if (hasResearchMax) {
                Object v = body.get("researchMaxSearches");
                researchMax = v instanceof Number num ? num.intValue()
                        : Integer.parseInt(String.valueOf(v).strip());
            }
            java.util.Map<String, Integer> roundsToSave = new java.util.HashMap<>();
            for (String family : List.of("chat", "research")) {
                String key = family + "RoundTrips";
                if (body.containsKey(key)) {
                    Object v = body.get(key);
                    int n = v instanceof Number num ? num.intValue()
                            : Integer.parseInt(String.valueOf(v).strip());
                    roundsToSave.put(family, n);
                }
            }
            Boolean autoResume = null;
            if (body.containsKey("autoResume")) {
                Object v = body.get("autoResume");
                autoResume = v instanceof Boolean bool ? bool
                        : Boolean.parseBoolean(String.valueOf(v).strip());
            }
            Double freqPenalty = null;
            boolean hasFreq = body.containsKey("frequencyPenalty");
            if (hasFreq) {
                Object v = body.get("frequencyPenalty");
                freqPenalty = v == null ? null
                        : (v instanceof Number num ? num.doubleValue()
                                : Double.parseDouble(String.valueOf(v).strip()));
            }
            Double presPenalty = null;
            boolean hasPres = body.containsKey("presencePenalty");
            if (hasPres) {
                Object v = body.get("presencePenalty");
                presPenalty = v == null ? null
                        : (v instanceof Number num ? num.doubleValue()
                                : Double.parseDouble(String.valueOf(v).strip()));
            }
            String classifyProfileId = null;
            boolean hasClassifyProfile = body.containsKey("classifyProfileId");
            if (hasClassifyProfile) {
                classifyProfileId = String.valueOf(body.get("classifyProfileId") == null ? ""
                        : body.get("classifyProfileId")).strip();
                if (!classifyProfileId.isEmpty() && profileCatalog.findById(classifyProfileId) == null) {
                    return Map.of("ok", false, "error", "模型档案不存在：" + classifyProfileId);
                }
            }
            String defaultEffort = null;
            boolean hasDefaultEffort = body.containsKey("defaultReasoningEffort");
            if (hasDefaultEffort) {
                defaultEffort = String.valueOf(body.get("defaultReasoningEffort") == null ? ""
                        : body.get("defaultReasoningEffort")).strip();
            }
            String classifyEffort = null;
            boolean hasClassifyEffort = body.containsKey("classifyReasoningEffort");
            if (hasClassifyEffort) {
                classifyEffort = String.valueOf(body.get("classifyReasoningEffort") == null ? ""
                        : body.get("classifyReasoningEffort")).strip();
            }
            String visionProfileId = null;
            boolean hasVisionProfile = body.containsKey("visionProfileId");
            if (hasVisionProfile) {
                visionProfileId = String.valueOf(body.get("visionProfileId") == null ? ""
                        : body.get("visionProfileId")).strip();
                if (!visionProfileId.isEmpty() && profileCatalog.findById(visionProfileId) == null) {
                    return Map.of("ok", false, "error", "模型档案不存在：" + visionProfileId);
                }
            }

            // ===== 阶段二：全量落库 =====
            for (Map.Entry<String, Double> e : tempsToSave) {
                tuningSettings.saveTemperature(e.getKey(), e.getValue());
            }
            if (hasResearchMax) {
                tuningSettings.saveResearchMaxSearches(researchMax);
            }
            for (Map.Entry<String, Integer> e : roundsToSave.entrySet()) {
                tuningSettings.saveRoundTrips(e.getKey(), e.getValue());
            }
            if (autoResume != null) {
                tuningSettings.saveAutoResume(autoResume);
            }
            if (hasFreq) {
                tuningSettings.saveSamplingPenalty("frequency", freqPenalty);
            }
            if (hasPres) {
                tuningSettings.saveSamplingPenalty("presence", presPenalty);
            }
            if (hasClassifyProfile) {
                tuningSettings.saveClassifyProfileId(classifyProfileId);
            }
            if (hasDefaultEffort) {
                tuningSettings.saveDefaultReasoningEffort(defaultEffort);
            }
            if (hasClassifyEffort) {
                tuningSettings.saveClassifyReasoningEffort(classifyEffort);
            }
            if (hasVisionProfile) {
                tuningSettings.saveVisionProfileId(visionProfileId);
            }
            savePlanExecuteTuning(body);

            // assistant 构建期参数变化 → 失效缓存（轮数预算 / 采样惩罚 / 分类器档案）
            boolean needInvalidate = !roundsToSave.isEmpty()
                    || hasFreq || hasPres || hasClassifyProfile;
            if (needInvalidate) {
                registry.invalidateAllProfiles();
                log.info("assistant 构建期参数已更新（轮数/采样/分类器档案），缓存全部失效");
            }
            return agentTuning();
        } catch (IllegalArgumentException e) {
            // 含 NumberFormatException（数值格式错）、saveXxx 显式抛（范围/档位校验）
            return Map.of("ok", false, "error", e.getMessage());
        }
    }

    /**
     * 落库自动规划执行相关参数（PLAN-AUTO-PLAN-EXECUTE）。只在本次全部校验通过后调用：
     * 上面的解析阶段抛错时走不到这里。整数字段传空 = 清除自定义、回到默认。
     */
    private void savePlanExecuteTuning(Map<String, Object> body) {
        Boolean planAutoFirst = boolOf(body, "planAutoFirst");
        Boolean planRequireApproval = boolOf(body, "planRequireApproval");
        Boolean planCompletionGate = boolOf(body, "planCompletionGate");
        // 范围校验先行：任何一个越界都在落库前抛出，不留下改了一半的状态
        for (String key : List.of("planGateMaxContinuations", "todoMaxInProgress",
                "llmTransientRetries", "llmBackoffMaxMs")) {
            Long v = longOf(body, key);
            if (v != null) {
                tuningSettings.checkInt(planKeyOf(key), v);
            }
        }
        if (planAutoFirst != null) {
            tuningSettings.savePlanFlag(AgentTuningSettings.KEY_PLAN_AUTO_PLAN_FIRST, planAutoFirst);
        }
        if (planRequireApproval != null) {
            tuningSettings.savePlanFlag(AgentTuningSettings.KEY_PLAN_REQUIRE_APPROVAL, planRequireApproval);
        }
        if (planCompletionGate != null) {
            tuningSettings.savePlanFlag(AgentTuningSettings.KEY_PLAN_COMPLETION_GATE, planCompletionGate);
        }
        for (String key : List.of("planGateMaxContinuations", "todoMaxInProgress",
                "llmTransientRetries", "llmBackoffMaxMs")) {
            Long v = longOf(body, key);
            if (v != null) {
                tuningSettings.saveInt(planKeyOf(key), v);
            } else if (body.containsKey(key)) {
                tuningSettings.clearInt(planKeyOf(key));
            }
        }
    }

    /** 设置页字段名 → db 键。 */
    private static String planKeyOf(String field) {
        return switch (field) {
            case "planGateMaxContinuations" -> AgentTuningSettings.KEY_PLAN_GATE_MAX_CONTINUATIONS;
            case "todoMaxInProgress" -> AgentTuningSettings.KEY_TODO_MAX_IN_PROGRESS;
            case "llmTransientRetries" -> AgentTuningSettings.KEY_LLM_TRANSIENT_RETRIES;
            default -> AgentTuningSettings.KEY_LLM_BACKOFF_MAX_MS;
        };
    }

    /** 运行环境总览：app / java / os / paths。 */
    @GetMapping("/runtime")
    public Map<String, Object> runtime() {
        return runtimeInfo.snapshot();
    }

    /**
     * 就绪探测（PLAN-DESKTOP：桌面壳 sidecar 启动画面轮询）。
     *
     * <p>轻量端点：能返回 200 即代表 Web 容器已监听、应用可用，壳据此把启动画面
     * 导航到真实 UI。不返回完整快照，避免轮询期反复遍历文件系统。
     */
    @GetMapping("/runtime/ready")
    public Map<String, Object> ready() {
        return runtimeInfo.readyInfo();
    }

    /** 日志目录状态（含默认目录与当前来源）。 */
    @GetMapping("/runtime/logs")
    public Map<String, Object> logStatus() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("dir", logDirSettings.current().toString());
        m.put("source", logDirSettings.source());
        m.put("defaultDir", logDirSettings.defaultDir().toString());
        return m;
    }

    /**
     * 切换日志目录（空字符串 = 恢复默认目录）。
     *
     * <p>返回 {@code ok=false} 时不改任何东西；日志是否真的切成功由 {@code relocated} 说明
     * （例如打包成 jar 后未重新初始化 logback 时可能为 false，此时目录已落库，重启后生效）。
     */
    @PutMapping("/runtime/logs/dir")
    public Map<String, Object> setLogDir(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("dir");
        String target = raw == null ? "" : String.valueOf(raw);
        Path previous = logDirSettings.current();
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Path saved = logDirSettings.save(target);
            boolean relocated = logbackRelocator.relocate(saved);
            result.put("ok", true);
            result.put("dir", saved.toString());
            result.put("relocated", relocated);
            if (!relocated) {
                result.put("message", "目录已保存；当前进程未重新绑定 logback 输出，重启后生效");
            } else {
                result.put("message", "日志目录已切换");
            }
            log.info("日志目录切换: {} -> {}（relocated={}）", previous, saved, relocated);
            return result;
        } catch (IllegalArgumentException e) {
            log.warn("日志目录切换被拒绝: target={} reason={}", target, e.getMessage());
            result.put("ok", false);
            result.put("error", e.getMessage());
            return result;
        } catch (RuntimeException e) {
            // 未预期异常：把配置回滚到切换前的目录，保持「库=实际」一致
            try {
                logDirSettings.save(previous.toString());
            } catch (RuntimeException rollbackError) {
                log.error("日志目录回滚失败: {}", rollbackError.getMessage());
            }
            result.put("ok", false);
            result.put("error", "切换失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return result;
        }
    }
}
