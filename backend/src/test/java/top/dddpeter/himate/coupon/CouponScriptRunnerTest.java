package top.dddpeter.himate.coupon;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.SessionMetaStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CouponScriptRunner 单测：用 stub python 脚本验证进程封装的硬规则——
 * 代理变量剥离 / 时区固定 / JSON 解析 / 错误码 / 超时杀 / token 脱敏。
 * 不依赖真实 meituan-coupon 技能（M0 未迁移）。本机无 python 时整体跳过。
 */
class CouponScriptRunnerTest {

    @TempDir
    Path tempDir;

    private static boolean pythonAvailable = false;

    @BeforeAll
    static void checkPython() {
        try {
            Process p = new ProcessBuilder("python", "-c", "print(1)").start();
            pythonAvailable = p.waitFor(15, TimeUnit.SECONDS) && p.exitValue() == 0;
            p.destroyForcibly();
        } catch (Exception e) {
            pythonAvailable = false;
        }
    }

    /** 在临时技能目录写一个 stub 脚本与 token 文件，构建 runner（timeout 可调）。 */
    private CouponScriptRunner newRunner(String scriptName, String scriptBody, int timeoutSeconds) throws Exception {
        Path skillDir = tempDir.resolve("skill-" + System.nanoTime());
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve(scriptName), scriptBody, StandardCharsets.UTF_8);
        // token 文件在位，走认证前置的脚本路径（termsCheck/tokenVerify 会先读 token）
        Files.writeString(tempDir.resolve("tokens.json"),
                "{\"user_token\":\"ut-secret-abc123xyz\",\"phone_masked\":\"138****5678\"}",
                StandardCharsets.UTF_8);

        var ds = new org.springframework.jdbc.datasource.SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("settings.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);

        CouponProperties props = new CouponProperties();
        props.setSkillDir(skillDir.toString());
        props.setAuthFile(tempDir.resolve("tokens.json").toString());
        props.setPython("python");
        props.setScriptTimeoutSeconds(timeoutSeconds);
        CouponSettings settings = new CouponSettings(new SessionMetaStore(jdbc), props);
        return new CouponScriptRunner(settings);
    }

    /** stub 脚本的真实落盘路径（在 skillDir 子目录，不在 tempDir 根）。 */
    private Path script(CouponScriptRunner runner, String name) {
        return runner.settings().skillDir().resolve(name);
    }

    @Test
    void 环境隔离_代理变量被剥离且时区固定上海() throws Exception {
        Assumptions.assumeTrue(pythonAvailable, "本机无 python，跳过");
        String body = """
                import os, json
                hits = {k: v for k, v in os.environ.items()
                        if k.upper() in ('HTTP_PROXY', 'HTTPS_PROXY', 'ALL_PROXY', 'NO_PROXY')}
                print(json.dumps({"code": "OK", "tz": os.environ.get("TZ", ""), "proxies": hits}))
                """;
        CouponScriptRunner runner = newRunner("auth.py", body, 30);
        // termsCheck 走 auth.py；stub 不看参数，直接回显进程环境
        CouponResult r = runner.termsCheck();
        assertTrue(r.success(), "stub 脚本应成功: " + r.raw());
        com.alibaba.fastjson2.JSONObject j = com.alibaba.fastjson2.JSONObject.parseObject(lastJsonOf(r.raw()));
        assertEquals("Asia/Shanghai", j.getString("tz"), "TZ 应固定上海");
        assertTrue(j.getJSONObject("proxies").isEmpty(), "代理变量应被剥离: " + j.getJSONObject("proxies"));
    }

    @Test
    void 成功输出解析券明细与首次标记() throws Exception {
        Assumptions.assumeTrue(pythonAvailable, "本机无 python，跳过");
        String body = """
                import json
                print("[log] some noisy line")
                print(json.dumps({"code": "OK", "is_first_issue": True,
                                  "coupons": [{"name": "外卖红包", "amount": "¥8", "expiry": "7天内有效"}]}))
                """;
        CouponScriptRunner runner = newRunner("issue.py", body, 30);
        CouponResult r = runner.runScript(List.of(script(runner, "issue.py").toString()), null);
        assertTrue(r.success());
        assertTrue(r.isFirstIssue());
        assertEquals(1, r.coupons().size());
        assertEquals("外卖红包", r.coupons().get(0).name());
        assertEquals("¥8", r.coupons().get(0).amount());
    }

    @Test
    void 错误码解析_已领取() throws Exception {
        Assumptions.assumeTrue(pythonAvailable, "本机无 python，跳过");
        String body = """
                import json
                print(json.dumps({"code": "ALREADY_RECEIVED"}))
                """;
        CouponScriptRunner runner = newRunner("issue.py", body, 30);
        CouponResult r = runner.runScript(List.of(script(runner, "issue.py").toString()), null);
        assertFalse(r.success());
        assertTrue(r.isAlreadyReceived());
    }

    @Test
    void 超时强制杀进程返回TIMEOUT() throws Exception {
        Assumptions.assumeTrue(pythonAvailable, "本机无 python，跳过");
        String body = """
                import time
                time.sleep(20)
                print("{}")
                """;
        CouponScriptRunner runner = newRunner("issue.py", body, 5);
        long start = System.currentTimeMillis();
        CouponResult r = runner.runScript(List.of(script(runner, "issue.py").toString()), null);
        assertFalse(r.success());
        assertEquals("TIMEOUT", r.errorCode());
        assertTrue(System.currentTimeMillis() - start < 15000, "应在超时后及时返回");
    }

    @Test
    void 输出中的完整token被脱敏() throws Exception {
        Assumptions.assumeTrue(pythonAvailable, "本机无 python，跳过");
        // stub 把收到的 --token 参数值原样打印（模拟脚本异常回显）
        String body = """
                import sys
                print(sys.argv[-1])
                """;
        CouponScriptRunner runner = newRunner("issue.py", body, 30);
        String token = "ut-secret-abc123xyz";
        CouponResult r = runner.runScript(List.of(script(runner, "issue.py").toString(),
                "--token", token), token);
        assertFalse(r.raw().contains(token), "raw 输出不得包含完整 token: " + r.raw());
        assertTrue(r.raw().contains("«REDACTED»"), "token 应被替换为占位符");
    }

    /** 从（可能多行）输出里取最后一个 JSON 行。 */
    private static String lastJsonOf(String raw) {
        String[] lines = raw.split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String c = lines[i].trim();
            if (c.startsWith("{") && c.endsWith("}")) {
                return c;
            }
        }
        return "{}";
    }
}
