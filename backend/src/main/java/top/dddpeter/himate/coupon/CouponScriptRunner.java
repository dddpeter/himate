package top.dddpeter.himate.coupon;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * meituan-coupon 技能脚本执行器（PLAN-MEITUAN-COUPON M1）。
 *
 * <p>Java 侧只做进程封装，不重写美团协议。硬规则内建：
 * <ul>
 *   <li>环境固定 {@code TZ=Asia/Shanghai}（Critical Rule #15 时区）；</li>
 *   <li><b>剥离全部代理环境变量</b>（HTTP_PROXY/HTTPS_PROXY/ALL_PROXY 大小写共 6 个，
 *       美团国内 API 撞代理必报 Unknown scheme——2026-12-01 实测坑）；</li>
 *   <li>超时（默认 30s，可配）到点 {@code destroyForcibly}；</li>
 *   <li><b>token 安全</b>（Critical Rule #10）：user_token 只从 token 文件读取后
 *       作为子进程参数传入，任何日志/异常/返回 raw 都经过 {@link #redact} 脱敏。</li>
 * </ul>
 *
 * <p>TODO(SCRIPT)：以下 CLI 签名与输出字段按 PLAN 文档记录搭建，待技能脚本迁移到本机（M0）
 * 后与真实脚本联调校准——尤其是 JSON 输出字段名（code/is_first_issue/coupons 等）。
 */
@Component
public class CouponScriptRunner {

    private static final Logger log = LoggerFactory.getLogger(CouponScriptRunner.class);

    /** 必须剥离的代理环境变量（美团国内 API 撞代理必炸）。 */
    private static final List<String> PROXY_VARS = List.of(
            "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY",
            "http_proxy", "https_proxy", "all_proxy");

    private final CouponSettings settings;

    public CouponScriptRunner(CouponSettings settings) {
        this.settings = settings;
    }

    /** 设置访问器（工具层展示/单测使用）。 */
    public CouponSettings settings() {
        return settings;
    }

    // ==================== 脚本调用面（CouponAuthService/CouponTools 使用） ====================

    /** 校验本地 token 是否有效。 */
    public CouponResult tokenVerify() {
        String token = readUserToken();
        if (token == null) {
            return CouponResult.fail("NO_TOKEN", "");
        }
        // TODO(SCRIPT): auth.py token-verify 的实际参数与输出字段待 M0 联调校准
        return runScript(List.of(scriptPath("auth.py"), "token-verify", "--token", token), token);
    }

    /** 领券（每天一码，脚本自动复用当日码——Critical Rule #8）。 */
    public CouponResult issue(String token, String phoneMasked) {
        // TODO(SCRIPT): issue.py --token <t> --phone-masked <p> 签名按 PLAN 文档，待校准
        return runScript(List.of(scriptPath("issue.py"),
                "--token", token, "--phone-masked", phoneMasked == null ? "" : phoneMasked), token);
    }

    /** 查询领券记录（token 维度）。 */
    public CouponResult queryByToken(String token) {
        // TODO(SCRIPT): query.py 输出结构待校准（token 维度优先，空则 phone 维度兜底）
        return runScript(List.of(scriptPath("query.py"), "--token", token), token);
    }

    /** 查询领券记录（phone 维度兜底）。 */
    public CouponResult queryByPhone(String phoneMasked) {
        return runScript(List.of(scriptPath("query.py"),
                "--phone-masked", phoneMasked == null ? "" : phoneMasked), null);
    }

    /** 协议（terms）状态检查。 */
    public CouponResult termsCheck() {
        String token = readUserToken();
        if (token == null) {
            return CouponResult.fail("NO_TOKEN", "");
        }
        // TODO(SCRIPT): auth.py terms-check 输出待校准
        return runScript(List.of(scriptPath("auth.py"), "terms-check", "--token", token), token);
    }

    /** 发送登录验证码（只能由用户在聊天中主动发起——Critical Rule #12）。 */
    public CouponResult sendSms(String phone) {
        // TODO(SCRIPT): auth.py send-sms 输出的 redirect_url 字段（SMS 安全验证）待校准
        return runScript(List.of(scriptPath("auth.py"), "send-sms", "--phone", phone == null ? "" : phone), null);
    }

    /** 提交验证码完成登录。 */
    public CouponResult verifySms(String phone, String code) {
        return runScript(List.of(scriptPath("auth.py"), "verify",
                "--phone", phone == null ? "" : phone, "--code", code == null ? "" : code), null);
    }

    // ==================== 进程执行核心 ====================

    /**
     * 执行一条脚本命令并解析输出。包内可覆写（单测用 stub 脚本验证环境隔离/超时/解析）。
     *
     * @param args  命令参数（第 0 位是解释器+脚本路径之后的部分由调用方组装）
     * @param token 本次调用涉及的 user_token（用于输出脱敏；可为 null）
     */
    protected CouponResult runScript(List<String> args, String token) {
        long start = System.currentTimeMillis();
        List<String> command = new ArrayList<>();
        command.add(settings.python());
        command.addAll(args);
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(settings.skillDir().toFile());
            scrubEnvironment(pb);
            process = pb.start();
            final Process proc = process;
            List<String> lines = new ArrayList<>();
            Thread reader = new Thread(() -> readLines(proc, lines), "coupon-script-reader");
            reader.setDaemon(true);
            reader.start();
            boolean finished = process.waitFor(settings.timeoutSeconds(), TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                reader.join(2000);
                String raw = redact(String.join("\n", lines), token);
                log.warn("领券脚本超时被杀: args0={} timeout={}s", safeArg(args), settings.timeoutSeconds());
                return CouponResult.fail("TIMEOUT", raw);
            }
            reader.join(2000);
            String raw = redact(String.join("\n", lines), token);
            int exit = process.exitValue();
            CouponResult parsed = parseOutput(raw, exit);
            log.info("领券脚本执行: args0={} exit={} success={} cost={}ms",
                    safeArg(args), exit, parsed.success(), System.currentTimeMillis() - start);
            return parsed;
        } catch (Exception e) {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
            String msg = redact(String.valueOf(e.getMessage()), token);
            log.warn("领券脚本执行失败: args0={} error={}", safeArg(args), msg);
            return CouponResult.fail("SCRIPT_ERROR", msg);
        }
    }

    /** 固定时区 + 剥离代理变量（继承其余父进程环境）。 */
    private void scrubEnvironment(ProcessBuilder pb) {
        Map<String, String> env = pb.environment();
        env.put("TZ", "Asia/Shanghai");
        for (String key : PROXY_VARS) {
            env.remove(key);
        }
    }

    private static void readLines(Process process, List<String> sink) {
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                synchronized (sink) {
                    sink.add(line);
                }
            }
        } catch (Exception ignored) {
            // 进程被杀/流关闭都属正常，留已读到的内容
        }
    }

    /**
     * 解析脚本输出：TODO(SCRIPT) 假设 stdout 最后一行 JSON（失败时含 code 字段）。
     * 真实脚本联调后按 response-copy.md / 脚本文档校准字段名。
     */
    protected CouponResult parseOutput(String raw, int exitCode) {
        String jsonLine = lastJsonLine(raw);
        if (jsonLine == null) {
            if (exitCode != 0) {
                return CouponResult.fail("SCRIPT_ERROR", abbreviate(raw));
            }
            return CouponResult.fail("PARSE_FAIL", abbreviate(raw));
        }
        try {
            JSONObject json = JSONObject.parseObject(jsonLine);
            String code = json.getString("code");
            boolean success = exitCode == 0 && (code == null || "OK".equalsIgnoreCase(code) || "SUCCESS".equalsIgnoreCase(code));
            if (!success) {
                return CouponResult.fail(code == null ? "SCRIPT_ERROR" : code, abbreviate(raw));
            }
            boolean firstIssue = json.getBooleanValue("is_first_issue");
            List<CouponResult.CouponView> coupons = parseCoupons(json);
            return CouponResult.ok(firstIssue, coupons, abbreviate(raw));
        } catch (Exception e) {
            return CouponResult.fail("PARSE_FAIL", abbreviate(raw));
        }
    }

    /** TODO(SCRIPT): 券数组字段名假设为 coupons[]，元素含 name/amount/expiry，待联调校准。 */
    private static List<CouponResult.CouponView> parseCoupons(JSONObject json) {
        List<CouponResult.CouponView> result = new ArrayList<>();
        JSONArray arr = json.getJSONArray("coupons");
        if (arr == null) {
            return result;
        }
        for (int i = 0; i < arr.size(); i++) {
            JSONObject c = arr.getJSONObject(i);
            if (c == null) {
                continue;
            }
            result.add(new CouponResult.CouponView(
                    c.getString("name") == null ? "（未知券）" : c.getString("name"),
                    c.getString("amount") == null ? "" : c.getString("amount"),
                    c.getString("expiry") == null ? "" : c.getString("expiry")));
        }
        return result;
    }

    /** 找出输出中最后一行以 { 开头且能构成 JSON 对象的行（跳过脚本自打印的日志行）。 */
    private static String lastJsonLine(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String[] lines = raw.split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String candidate = lines[i].trim();
            if (candidate.startsWith("{") && candidate.endsWith("}")) {
                return candidate;
            }
        }
        return null;
    }

    // ==================== token 读取与脱敏 ====================

    /**
     * 从 token 文件读 user_token（Critical Rule #9/#10：只读本地原文件，不落日志不落库）。
     * TODO(SCRIPT): 字段名假设为 user_token，待联调校准。
     */
    public String readUserToken() {
        Path file = settings.authFile();
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            JSONObject json = JSONObject.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            String token = json.getString("user_token");
            return token == null || token.isBlank() ? null : token;
        } catch (Exception e) {
            log.warn("读取 token 文件失败（不输出内容）: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 从 token 文件读脱敏手机号（issue.py --phone-masked 参数来源）。
     * TODO(SCRIPT): 字段名假设为 phone_masked，待联调校准。
     */
    public String readPhoneMasked() {
        Path file = settings.authFile();
        if (!Files.isRegularFile(file)) {
            return "";
        }
        try {
            JSONObject json = JSONObject.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            String masked = json.getString("phone_masked");
            return masked == null ? "" : masked;
        } catch (Exception e) {
            log.warn("读取脱敏手机号失败（不输出内容）: {}", e.getMessage());
            return "";
        }
    }

    /** token 脱敏的统一出口：替换文本中出现的完整 token。 */
    private static String redact(String text, String token) {
        if (text == null) {
            return "";
        }
        if (token != null && !token.isBlank() && text.contains(token)) {
            return text.replace(token, "«REDACTED»");
        }
        return text;
    }

    /** 日志安全：只保留首个参数名（脚本名），绝不拼参数值（可能含 token/手机号）。 */
    private static String safeArg(List<String> args) {
        return args.size() > 1 ? String.valueOf(args.get(1)) : "unknown";
    }

    private static String abbreviate(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.length() > 2000 ? raw.substring(0, 2000) + "…（截断）" : raw;
    }

    /** 脚本绝对路径（技能目录下）；文件缺失时执行会报错，由健康探针提前暴露。 */
    private String scriptPath(String name) {
        return settings.skillDir().resolve(name).toString();
    }

    /** 环境快照（单测/健康探针诊断用）：确认代理变量确实被剥离。 */
    protected Map<String, String> environmentAfterScrub() {
        ProcessBuilder pb = new ProcessBuilder("true");
        scrubEnvironment(pb);
        return new LinkedHashMap<>(pb.environment());
    }

    /** 供 CouponTools 展示的执行超时（秒）。 */
    public int timeoutSeconds() {
        return settings.timeoutSeconds();
    }
}
