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
        m.put("loopGuard", tuningSettings.loopGuardEnabled());
        m.put("loopGuardSource", tuningSettings.dbLoopGuardSet() ? "db" : "default");
        m.put("classifyProfileId", tuningSettings.classifyProfileIdOrDefault());
        m.put("defaultReasoningEffort", tuningSettings.defaultReasoningEffortOrEmpty());
        m.put("classifyReasoningEffort", tuningSettings.classifyReasoningEffortOrEmpty());
        return m;
    }

    /** 保存 Agent 参数（temperatures.{chat|research|docqa|classify} + researchMaxSearches 任意子集）。 */
    @PutMapping("/runtime/agent-tuning")
    public Map<String, Object> putAgentTuning(@RequestBody Map<String, Object> body) {
        try {
            if (body.get("temperatures") instanceof Map<?, ?> temps) {
                for (Map.Entry<?, ?> e : temps.entrySet()) {
                    if (e.getKey() == null || e.getValue() == null) {
                        continue;
                    }
                    double v = e.getValue() instanceof Number n ? n.doubleValue()
                            : Double.parseDouble(String.valueOf(e.getValue()).strip());
                    tuningSettings.saveTemperature(String.valueOf(e.getKey()), v);
                }
            }
            if (body.containsKey("researchMaxSearches")) {
                Object v = body.get("researchMaxSearches");
                int n = v instanceof Number num ? num.intValue()
                        : Integer.parseInt(String.valueOf(v).strip());
                tuningSettings.saveResearchMaxSearches(n);
            }
            boolean roundTripsChanged = false;
            for (String family : List.of("chat", "research")) {
                String key = family + "RoundTrips";
                if (body.containsKey(key)) {
                    Object v = body.get(key);
                    int n = v instanceof Number num ? num.intValue()
                            : Integer.parseInt(String.valueOf(v).strip());
                    tuningSettings.saveRoundTrips(family, n);
                    roundTripsChanged = true;
                }
            }
            if (body.containsKey("autoResume")) {
                Object v = body.get("autoResume");
                boolean b = v instanceof Boolean bool ? bool : Boolean.parseBoolean(String.valueOf(v).strip());
                tuningSettings.saveAutoResume(b);
            }
            if (body.containsKey("loopGuard")) {
                Object v = body.get("loopGuard");
                boolean b = v instanceof Boolean bool ? bool : Boolean.parseBoolean(String.valueOf(v).strip());
                tuningSettings.saveLoopGuardEnabled(b);
            }
            if (body.containsKey("classifyProfileId")) {
                // 空串=清除回 default 档案；非空须是存在的档案 id（防手滑存错值，分类请求一直报错）
                Object v = body.get("classifyProfileId");
                String pid = String.valueOf(v == null ? "" : v).strip();
                if (!pid.isEmpty() && profileCatalog.findById(pid) == null) {
                    return Map.of("ok", false, "error", "模型档案不存在：" + pid);
                }
                tuningSettings.saveClassifyProfileId(pid);
                // 分类器缓存按 profileId 失效（getClassifier 双检锁自带），无需手动清
            }
            if (body.containsKey("defaultReasoningEffort")) {
                Object v = body.get("defaultReasoningEffort");
                String effort = String.valueOf(v == null ? "" : v).strip();
                // 档位合法性由 saveDefaultReasoningEffort 校验（非法值抛 IllegalArgumentException → 下方 catch）
                tuningSettings.saveDefaultReasoningEffort(effort);
            }
            if (body.containsKey("classifyReasoningEffort")) {
                Object v = body.get("classifyReasoningEffort");
                String effort = String.valueOf(v == null ? "" : v).strip();
                tuningSettings.saveClassifyReasoningEffort(effort);
            }
            if (roundTripsChanged) {
                // 轮数预算是 assistant 构建期参数：失效全部缓存，下轮对话按新预算重建
                registry.invalidateAllProfiles();
                log.info("工具轮数预算已更新，assistant 缓存已全部失效");
            }
            return agentTuning();
        } catch (IllegalArgumentException e) {
            // 含 NumberFormatException（数值格式错）与参数范围校验失败
            return Map.of("ok", false, "error", e.getMessage());
        }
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
