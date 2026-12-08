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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import top.dddpeter.himate.config.McpConfigStore;
import top.dddpeter.himate.config.McpManager;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP 管理端点（PLAN-V3 R3）：列出 server 与连接状态、工具清单，支持热重载、
 * 粘贴批量导入与删除。
 *
 * <p>重载后已缓存的 assistant 也会用上新工具（经 {@code McpFirstToolProvider} 每次取当前 provider），
 * 因此这里不需要逐出模型缓存。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class McpController {

    private static final Logger log = LoggerFactory.getLogger(McpController.class);

    private final McpManager manager;
    private final McpConfigStore store;

    public McpController(McpManager manager, McpConfigStore store) {
        this.manager = manager;
        this.store = store;
    }

    /** MCP 状态总览：server 列表（含工具名）、配置文件路径、加载时间。 */
    @GetMapping("/mcp")
    public Map<String, Object> list() {
        return snapshot(null);
    }

    /** 重新读取 mcp.json 并重建客户端（关闭旧客户端）。 */
    @PostMapping("/mcp/reload")
    public Map<String, Object> reload() {
        try {
            List<McpManager.ServerStatus> statuses = manager.reload();
            long connected = statuses.stream().filter(McpManager.ServerStatus::connected).count();
            Map<String, Object> m = snapshot(connected + " 个 server 已连接，重载完成");
            m.put("ok", true);
            return m;
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("MCP 重载失败: {}", msg);
            Map<String, Object> m = snapshot(null);
            m.put("ok", false);
            m.put("error", "重载失败：" + msg);
            return m;
        }
    }

    /**
     * 粘贴导入：body {@code {"json":"...", "target":"user|project", "overwrite":false, "dryRun":false}}。
     *
     * <p>dryRun 只解析并返回 add/replace/skip 预览，不落盘；正式导入后自动重载客户端，
     * 已缓存的 assistant 下一轮即用上新工具。
     */
    @PostMapping("/mcp/import")
    public Map<String, Object> importServers(@RequestBody(required = false) Map<String, Object> body) {
        if (body == null) {
            return fail("请粘贴 MCP 配置内容");
        }
        String raw = str(body.get("json"));
        if (raw == null || raw.isBlank()) {
            return fail("请粘贴 MCP 配置内容");
        }
        boolean overwrite = bool(body.get("overwrite"), false);
        boolean dryRun = bool(body.get("dryRun"), false);
        McpConfigStore.Target target;
        try {
            target = McpConfigStore.Target.parse(str(body.get("target")));
        } catch (IllegalArgumentException e) {
            return fail(e.getMessage());
        }

        McpConfigStore.Result result;
        try {
            result = dryRun ? store.preview(raw, target, overwrite) : store.importServers(raw, target, overwrite);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return fail(e.getMessage() == null ? "导入失败" : e.getMessage());
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("dryRun", dryRun);
        m.put("target", result.target());
        m.put("configPath", result.configPath());
        m.put("entries", result.entries());
        m.put("addCount", result.addCount());
        m.put("replaceCount", result.replaceCount());
        m.put("skipCount", result.skipCount());
        m.put("warnings", result.warnings());
        if (dryRun) {
            m.put("message", "预览：" + result.addCount() + " 新增、" + result.replaceCount()
                    + " 替换、" + result.skipCount() + " 跳过（未写入）");
            return m;
        }
        String reloadMessage = reloadQuietly();
        Map<String, Object> snap = snapshot(null);
        m.put("servers", snap.get("servers"));
        m.put("total", snap.get("total"));
        m.put("connected", snap.get("connected"));
        m.put("loadedAt", snap.get("loadedAt"));
        m.put("message", "已导入 " + (result.addCount() + result.replaceCount()) + " 个 server，"
                + result.skipCount() + " 个跳过。" + reloadMessage);
        return m;
    }

    /**
     * 读取 server 的原始 JSON 定义（管理界面「编辑」预填用）。
     * {@code target=user|project}（默认 user）；条目不在目标文件时返回 ok=false。
     */
    @GetMapping("/mcp/servers/{name}/raw")
    public Map<String, Object> raw(@PathVariable String name,
                                   @RequestParam(value = "target", required = false) String target) {
        McpConfigStore.Target t;
        try {
            t = McpConfigStore.Target.parse(target);
        } catch (IllegalArgumentException e) {
            return fail(e.getMessage());
        }
        JsonNode config;
        try {
            config = store.readServer(name, t);
        } catch (IllegalStateException e) {
            return fail(e.getMessage());
        }
        if (config == null) {
            return fail("在" + (t == McpConfigStore.Target.USER ? "用户级" : "项目级")
                    + "配置中未找到 server「" + name + "」");
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("name", name);
        m.put("target", t.name().toLowerCase());
        m.put("config", config);
        return m;
    }

    /**
     * 删除 server 并重载。{@code target=user|project}（默认 user）；条目不在目标文件时返回 ok=false 说明。
     */
    @DeleteMapping("/mcp/servers/{name}")
    public Map<String, Object> delete(@PathVariable String name,
                                      @RequestParam(value = "target", required = false) String target) {
        McpConfigStore.Target t;
        try {
            t = McpConfigStore.Target.parse(target);
        } catch (IllegalArgumentException e) {
            return fail(e.getMessage());
        }
        boolean removed;
        try {
            removed = store.deleteServer(name, t);
        } catch (IllegalStateException e) {
            return fail(e.getMessage());
        }
        if (!removed) {
            return fail("在" + (t == McpConfigStore.Target.USER ? "用户级" : "项目级")
                    + "配置中未找到 server「" + name + "」，请确认来源后重试");
        }
        // 定向移除而非全量 reload：删除不再被其他 server 的建连耗时拖住（页面卡顿事故根因）
        McpConfigStore.Target other = t == McpConfigStore.Target.USER
                ? McpConfigStore.Target.PROJECT : McpConfigStore.Target.USER;
        String reloadMessage;
        if (store.contains(name, other)) {
            // 另一层级仍有同名条目：与全量 reload 同语义——按幸存定义重建并继续生效
            manager.removeServer(name);
            try {
                manager.enableOne(name);
                reloadMessage = "（另一层级仍有同名条目，已按其重建并继续生效）";
            } catch (IllegalStateException e) {
                reloadMessage = "（另一层级同名条目重建失败：" + e.getMessage() + "）";
            }
        } else {
            manager.removeServer(name);
            reloadMessage = "";
        }
        Map<String, Object> m = snapshot("已删除 server「" + name + "」" + reloadMessage);
        m.put("ok", true);
        m.put("name", name);
        return m;
    }

    /**
     * 启用/禁用 server：body {@code {"enabled":true, "target":"user|project"}}。
     *
     * <p>只改目标层级 mcp.json 的 enabled 字段，随后重载客户端；返回的状态就是「启用后是否真的可用」，
     * 前端据此显示可用/不可用指示器。
     */
    @PutMapping("/mcp/servers/{name}/enabled")
    public Map<String, Object> setEnabled(@PathVariable String name,
                                          @RequestBody(required = false) Map<String, Object> body) {
        if (body == null || body.get("enabled") == null) {
            return fail("缺少 enabled 参数");
        }
        boolean enabled = bool(body.get("enabled"), true);
        McpConfigStore.Target t;
        try {
            t = McpConfigStore.Target.parse(str(body.get("target")));
        } catch (IllegalArgumentException e) {
            return fail(e.getMessage());
        }
        boolean changed;
        try {
            changed = store.setEnabled(name, t, enabled);
        } catch (IllegalStateException e) {
            return fail(e.getMessage());
        }
        if (!changed) {
            return fail("在" + (t == McpConfigStore.Target.USER ? "用户级" : "项目级")
                    + "配置中未找到 server「" + name + "」，无法启停");
        }
        McpConfigStore.Target other = t == McpConfigStore.Target.USER
                ? McpConfigStore.Target.PROJECT : McpConfigStore.Target.USER;
        String warn = store.contains(name, other)
                ? "（另一层级也有同名条目，项目级优先，实际生效的是项目级）" : "";
        // 定向启停而非全量 reload：禁用即刻返回（旧客户端异步关闭），启用只建本 server 的客户端；
        // 另一层级同名覆盖时运行中的客户端语义不变，无需任何重建
        McpManager.ServerStatus now;
        String note;
        if (enabled) {
            try {
                now = manager.enableOne(name);
            } catch (IllegalStateException e) {
                return fail(e.getMessage());
            }
            note = now.connected() ? "" : "（初始化失败，已标记为不可用，鼠标悬停状态点看原因）";
        } else {
            now = manager.disableOne(name);
            note = "";
        }
        Map<String, Object> m = snapshot("已" + (enabled ? "启用" : "禁用") + " server「" + name + "」"
                + warn + (note.isEmpty() ? "" : "。" + note));
        m.put("ok", true);
        m.put("name", name);
        m.put("enabled", enabled);
        m.put("serverConnected", now != null && now.connected());
        m.put("toolCount", now == null ? 0 : now.toolCount());
        if (now != null && now.error() != null) {
            m.put("connectError", now.error());
        }
        return m;
    }

    /** 重载失败不回滚已写入的配置：返回提示，界面仍展示新配置里的 server 列表。 */
    private String reloadQuietly() {
        try {
            manager.reload();
            return "客户端已重载。";
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("MCP 导入后重载失败: {}", msg);
            return "配置已写入，但客户端重载失败：" + msg + "（可稍后点「重新加载」）";
        }
    }

    private static Map<String, Object> fail(String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("error", message);
        return m;
    }

    private static String str(Object raw) {
        return raw == null ? null : String.valueOf(raw);
    }

    private static boolean bool(Object raw, boolean fallback) {
        if (raw == null) {
            return fallback;
        }
        return raw instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(raw));
    }

    private Map<String, Object> snapshot(String message) {
        List<Map<String, Object>> servers = new ArrayList<>();
        for (McpManager.ServerStatus s : manager.statuses()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", s.name());
            item.put("type", s.type());
            item.put("url", s.url());
            if (s.commandSummary() != null && !s.commandSummary().isEmpty()) {
                item.put("command", s.commandSummary());
            }
            item.put("enabled", s.enabled());
            item.put("connected", s.connected());
            item.put("toolCount", s.toolCount());
            item.put("tools", s.tools());
            item.put("source", s.source());
            if (s.error() != null) {
                item.put("error", s.error());
            }
            servers.add(item);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("servers", servers);
        m.put("total", servers.size());
        m.put("connected", servers.stream().filter(x -> Boolean.TRUE.equals(x.get("connected"))).count());
        m.put("configPaths", manager.configPaths());
        m.put("loadedAt", manager.loadedAt());
        if (message != null) {
            m.put("message", message);
        }
        return m;
    }
}
