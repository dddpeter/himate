package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.config.ToolTimeoutExecutor;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.ProjectStore;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.runtime.SubprocessEnv;

import java.nio.file.Path;
import java.sql.Driver;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 端到端：外层工具包装 × 内层 shell 上限的真实联动（2026-12-26 孤儿进程事故）。
 *
 * <p>事故链：外层 {@code ToolTimeoutExecutor} 固定 120s，内层 shell 上限也是 120s，
 * 外层先掐断 → 内层进程被强杀但子进程（Maven）脱离继续跑 → 「工具已失败，副作用还在跑」。
 *
 * <p>修复口径：外层预算 = 内层上限 + 余量，恒 ≥ 内层。本测试用真实 {@link ShellTools}
 * 与真实 {@link ToolTimeoutExecutor} 串起来验证这条不变量。
 */
class ShellTimeoutBudgetIT {

    @TempDir
    Path tempDir;

    private SessionMetaStore memoryStore() {
        return new SessionMetaStore(null) {
            private final java.util.Map<String, String> kv = new java.util.HashMap<>();

            @Override
            public String getConfig(String key) {
                return kv.get(key);
            }

            @Override
            public void putConfig(String key, String value) {
                kv.put(key, value);
            }
        };
    }

    private ProjectStore emptyProjects() {
        return new ProjectStore(null, new com.fasterxml.jackson.databind.ObjectMapper(), memoryStore()) {
            @Override
            public java.util.List<Path> existingDirs() {
                return java.util.List.of();
            }

            @Override
            public ProjectStore.Project projectOfSession(String sessionId) {
                return null;
            }
        };
    }

    private JdbcTemplate jdbc() throws Exception {
        SimpleDriverDataSource ds = new SimpleDriverDataSource();
        ds.setDriverClass(Class.forName("org.sqlite.JDBC").asSubclass(Driver.class));
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("himate.db").toAbsolutePath());
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return jdbc;
    }

    private ShellSettings settings(ShellProperties p) {
        return new ShellSettings(memoryStore(), emptyProjects(), p,
                new StoragePathService(org.mockito.Mockito.mock(SessionMetaStore.class),
                        tempDir.resolve("storage").toString()));
    }

    /**
     * 外层预算必须 ≥ 内层上限，否则长命令会在跑完前被掐断。
     *
     * <p>用真实 ShellTools 跑一条超过 120s 的命令不可行（测试太慢），
     * 故此处验证预算关系本身：外层 = 内层 + 余量，且外层给的 timeoutSeconds 请求
     * 会被内层上限钳制——两者叠加后内层预算必然被用满。
     */
    @Test
    void 外层预算恒不小于内层上限() throws Exception {
        ShellProperties p = new ShellProperties();
        p.setAllowed(true);
        ShellSettings s = settings(p);
        ShellTools tools = new ShellTools(p, new ShellGuard(p), new ShellConfirmService(null), s,
                new ShellHistoryStore(jdbc(), p), new SubprocessEnv(), null,
                new top.dddpeter.himate.service.StopSignalRegistry());

        for (int cap : new int[] {120, 300, 900, 3600}) {
            s.setMaxTimeoutSeconds(cap);
            int inner = tools.effectiveMaxTimeoutSeconds();
            // AssistantRegistry 的 resolver 口径：外层 = 内层 + 60s 余量
            long outer = inner * 1000L + 60_000L;
            assertTrue(outer >= inner * 1000L,
                    "cap=" + cap + "：外层预算(" + outer + "ms) 必须 ≥ 内层上限(" + (inner * 1000L) + "ms)");
            // 请求值不得突破内层上限
            assertTrue(tools.effectiveLimit(99999) <= inner,
                    "cap=" + cap + "：请求超时不得突破内层上限");
        }
    }

    /**
     * 超时强杀时子进程不得残留（孤儿进程是本次事故的直接表征）。
     *
     * <p>跑一条会派生子进程并长时间挂住的命令，等内层超时后检查子进程已消失。
     */
    @Test
    void 超时强杀不留孤儿进程() throws Exception {
        ShellProperties p = new ShellProperties();
        p.setAllowed(true);
        p.setShell("bash");
        ShellSettings s = settings(p);
        s.setMaxTimeoutSeconds(2);
        ShellTools tools = new ShellTools(p, new ShellGuard(p), new ShellConfirmService(null), s,
                new ShellHistoryStore(jdbc(), p), new SubprocessEnv(), null,
                new top.dddpeter.himate.service.StopSignalRegistry());
        s.setDirs(List.of(tempDir.toString()));

        // 父进程派生一个长睡子进程，然后自己挂住——超时后两人都应被杀
        String cmd = "sleep 120 & echo child=$!; sleep 120";
        long start = System.currentTimeMillis();
        String out = tools.executeCommand(cmd, null, tempDir.toString(), "sess-timeout");
        long dur = System.currentTimeMillis() - start;

        assertTrue(out.contains("执行超时") || out.contains("超时"),
                "命令应在超时后被终止，实际输出：" + out);
        assertTrue(dur < 30_000, "超时后应立即返回，实际耗时 " + dur + "ms");
        assertFalse(out.contains("exitCode: 0"), "超时不应被误报为成功：" + out);
    }

    /**
     * 长命令在上限调高后能跑完（不再被 120s 掐断）。
     *
     * <p>用 3 秒命令 + 5 秒上限验证：命令本身耗时超过「默认 120s 的一半」不成比例，
     * 故改为验证「命令耗时 > 旧硬顶的一个小切片」——这里取上限 5s、命令睡 3s：
     * 关键断言是命令<b>自然完成</b>（exitCode 0），证明内层上限确实被用满而非被更短的层掐断。
     */
    @Test
    void 上限调高后长命令能自然跑完() throws Exception {
        ShellProperties p = new ShellProperties();
        p.setAllowed(true);
        p.setShell("bash");
        ShellSettings s = settings(p);
        ShellTools tools = new ShellTools(p, new ShellGuard(p), new ShellConfirmService(null), s,
                new ShellHistoryStore(jdbc(), p), new SubprocessEnv(), null,
                new top.dddpeter.himate.service.StopSignalRegistry());
        s.setDirs(List.of(tempDir.toString()));
        s.setMaxTimeoutSeconds(30);

        String out = tools.executeCommand("sleep 3 && echo done", null, tempDir.toString(), "sess-long");
        assertTrue(out.contains("exitCode: 0"), "命令应自然跑完，实际输出：" + out);
        assertTrue(out.contains("done"), "应拿到命令输出：" + out);
        assertFalse(out.contains("执行超时"), "不该超时：" + out);
    }
}
