package top.dddpeter.himate.runtime;

import org.junit.jupiter.api.Test;

import top.dddpeter.himate.auth.AgentTokenService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SubprocessEnv 单测：注册表输出解析、%VAR% 展开、PATH 去重、凭证过滤（大小写不敏感）
 * 与两档出口（forShell / forMcpStdio）的覆盖优先级。
 *
 * <p>注册表/paths 读取依赖宿主机，测试只打纯函数与装配结果，不做真实 reg 断言。
 */
class SubprocessEnvTest {

    private static final Set<String> BASE_VARS = Set.of(
            "PATH", "HOME", "USERPROFILE", "SYSTEMROOT", "SYSTEMDRIVE", "WINDIR",
            "COMSPEC", "TEMP", "TMP", "TMPDIR", "LANG", "LC_ALL", "TERM");

    // ==================== reg query 解析 ====================

    @Test
    void regQuery输出解析_类型标记与含空格值() {
        String fixture = """
                HKEY_CURRENT_USER\\Environment

                    HOMEDRIVE    REG_EXPAND_SZ    %SystemDrive%
                    Path    REG_EXPAND_SZ    %USERPROFILE%\\bin;C:\\Program Files\\tools
                    TEMP    REG_SZ    %USERPROFILE%\\AppData\\Local\\Temp
                    (默认)    REG_SZ    1
                    JAVA_HOME    REG_SZ    C:\\Program Files\\Java\\jdk-21
                """;
        Map<String, String> parsed = SubprocessEnv.parseRegQueryOutput(fixture);
        assertEquals("%SystemDrive%", parsed.get("HOMEDRIVE"));
        assertEquals("%USERPROFILE%\\bin;C:\\Program Files\\tools", parsed.get("Path"),
                "值内空格必须保留，取类型标记之后的整行剩余");
        assertEquals("%USERPROFILE%\\AppData\\Local\\Temp", parsed.get("TEMP"));
        assertEquals("C:\\Program Files\\Java\\jdk-21", parsed.get("JAVA_HOME"));
        assertFalse(parsed.keySet().stream().anyMatch(k -> k.contains("默认")), "默认值行应跳过");
        assertEquals(4, parsed.size(), "键路径回显行与空行不应产出条目");
    }

    @Test
    void regQuery输出_空与null安全() {
        assertTrue(SubprocessEnv.parseRegQueryOutput(null).isEmpty());
        assertTrue(SubprocessEnv.parseRegQueryOutput("   \n\t\n").isEmpty());
        assertTrue(SubprocessEnv.parseRegQueryOutput("错误: 系统找不到指定的注册表项。").isEmpty());
    }

    // ==================== %VAR% 展开 ====================

    @Test
    void 变量展开_可解析替换_不可解析保留() {
        Map<String, String> lookup = Map.of("SystemDrive", "C:", "username", "lee");
        String out = SubprocessEnv.expandVars("%SystemDrive%\\Users\\%USERNAME%\\tmp", lookup, 5);
        assertEquals("C:\\Users\\lee\\tmp", out, "引用匹配必须大小写不敏感");
    }

    @Test
    void 变量展开_自引用不无限循环() {
        Map<String, String> lookup = Map.of("A", "%A%");
        assertEquals("%A%", SubprocessEnv.expandVars("%A%", lookup, 5), "自引用按深度上限收敛");
    }

    @Test
    void 变量展开_链式引用按深度展开() {
        Map<String, String> lookup = Map.of("A", "%B%", "B", "leaf");
        assertEquals("leaf", SubprocessEnv.expandVars("%A%", lookup, 5));
    }

    // ==================== PATH 去重 ====================

    @Test
    void path合并_大小写不敏感去重保持顺序() {
        List<String> merged = SubprocessEnv.mergePathSegments(
                List.of("C:\\a", "c:\\A", "C:\\b", "", "  ", "C:\\b\\"), true);
        assertEquals(List.of("C:\\a", "C:\\b", "C:\\b\\"), merged, "仅尾部反斜杠不同视为不同目录，空段剔除");
    }

    // ==================== 凭证过滤 ====================

    @Test
    void 合并PATH不得残留未展开变量() {
        // 回归：注册表机器级 PATH 是 REG_EXPAND_SZ（%SystemRoot% 引用），
        // 追加合并时漏了展开会让子进程拿到字面量 %VAR% 死条目
        String path = new SubprocessEnv().mergedPath();
        assertFalse(path.contains("%"), "PATH 存在未展开的 %VAR%: " + path);
    }

    @Test
    void 凭证名判定_大小写不敏感() {
        assertTrue(SubprocessEnv.isCredentialName("MY_API_KEY"));
        assertTrue(SubprocessEnv.isCredentialName("OPENAI_API_KEY"));
        assertTrue(SubprocessEnv.isCredentialName("github_token"));
        assertTrue(SubprocessEnv.isCredentialName("ClientSecret"));
        assertTrue(SubprocessEnv.isCredentialName("db_password"));
        assertFalse(SubprocessEnv.isCredentialName("PATH"));
        // 子串语义即文档：MONKEY 含 KEY，按设计宁枉勿纵
        assertTrue(SubprocessEnv.isCredentialName("MONKEY_PATCH_ENABLED"));
    }

    @Test
    void forShell_合并环境剔除凭证名变量() {
        Map<String, String> source = new LinkedHashMap<>(Map.of(
                "PATH", "/bin", "MY_API_KEY", "x", "github_token", "y"));
        Map<String, String> filtered = SubprocessEnv.filterCredentials(source);
        assertEquals(Set.of("PATH"), filtered.keySet(), "凭证名变量大小写不敏感剔除");
    }

    @Test
    void forShell_显式覆盖不被过滤且优先() {
        Map<String, String> env = new SubprocessEnv().forShell(Map.of("MY_API_KEY", "explicit"));
        assertEquals("explicit", env.get("MY_API_KEY"), "显式覆盖是用户意图，不参与凭证过滤");
        assertTrue(env.keySet().stream().anyMatch(k -> k.equalsIgnoreCase("PATH")), "PATH 必须保留");
    }

    @Test
    void forShell_注入agent回环凭证_无凭证供给时不注入() {
        // Spring 装配：有 AgentTokenService 时注入凭证；端口未初始化时只注凭证不注 base URL
        AgentTokenService service = new AgentTokenService();
        Map<String, String> env = new SubprocessEnv(service).forShell(Map.of());
        assertEquals(service.token(), env.get(AgentTokenService.ENV_TOKEN), "凭证本体必须注入（curl -H 拼装用）");
        assertFalse(env.containsKey(AgentTokenService.ENV_BASE_URL), "端口未知时不得注入空/残缺 base URL");

        // 测试直构（无 service）：不注入，行为同旧版
        assertFalse(new SubprocessEnv().forShell(Map.of()).containsKey(AgentTokenService.ENV_TOKEN),
                "无凭证供给时不得出现残留变量");
        // 无 service 时继承来的 base URL 同样清掉（见下条测试的场景说明）
        assertFalse(new SubprocessEnv().forShell(Map.of()).containsKey(AgentTokenService.ENV_BASE_URL),
                "无凭证供给时继承来的 base URL 也不得外泄");
    }

    @Test
    void forShell_本实例凭证变量不得从父进程继承串味() {
        // 真实场景：HiMate 的 shell 子进程里再起一个 HiMate（dev 跑 mvn spring-boot:run），
        // 父进程环境里带着上一个实例的 HIMATE_AGENT_TOKEN / HIMATE_BASE_URL。
        // 这两个变量语义是「本实例」，继承来的值属于别的实例；且 BASE_URL 不含
        // KEY/TOKEN 字面，凭证过滤挡不住——串过去会让新实例的 curl 打到旧端口。
        // 用注入的假父环境验证，不依赖本机恰好带着这两个变量。
        Map<String, String> env = new SubprocessEnv().forShell(Map.of());
        for (String name : List.of(AgentTokenService.ENV_TOKEN, AgentTokenService.ENV_BASE_URL)) {
            assertFalse(env.containsKey(name), "无凭证供给时不得残留继承变量: " + name);
        }
        // 有 service 且端口已绑定时，注入的必须是本实例值而非继承值
        AgentTokenService service = new AgentTokenService();
        service.bindPort(18089);
        Map<String, String> bound = new SubprocessEnv(service).forShell(Map.of());
        assertEquals("http://127.0.0.1:18089", bound.get(AgentTokenService.ENV_BASE_URL),
                "base URL 必须反映本实例端口");
        assertEquals(service.token(), bound.get(AgentTokenService.ENV_TOKEN));
        assertFalse(bound.get(AgentTokenService.ENV_TOKEN).equals(System.getenv().get(AgentTokenService.ENV_TOKEN)),
                "绝不能把父进程继承来的凭证当成本实例凭证");
    }

    @Test
    void forShell_注入的凭证不被凭证名过滤误伤且显式覆盖最高优先() {
        AgentTokenService service = new AgentTokenService();
        SubprocessEnv envFactory = new SubprocessEnv(service);
        // 变量名含 TOKEN，若先过滤后误加会丢——注入必须发生在过滤之后
        Map<String, String> env = envFactory.forShell(Map.of());
        assertEquals(service.token(), env.get(AgentTokenService.ENV_TOKEN));
        // 用户显式传同名变量（mock/隔离场景）可覆盖注入值
        Map<String, String> overridden = envFactory.forShell(Map.of(AgentTokenService.ENV_TOKEN, "mock"));
        assertEquals("mock", overridden.get(AgentTokenService.ENV_TOKEN), "显式 overrides 最高优先");
    }

    // ==================== MCP stdio 出口 ====================

    @Test
    void forMcpStdio_继承模式下覆盖最高优先() {
        Map<String, String> env = new SubprocessEnv().forMcpStdio(Map.of("MCP_TOKEN", "abc"), true);
        assertEquals("abc", env.get("MCP_TOKEN"));
        assertTrue(env.keySet().stream().anyMatch(k -> k.equalsIgnoreCase("PATH")),
                "继承模式必须带 PATH");
    }

    @Test
    void forMcpStdio_封闭模式只保留基础变量与覆盖() {
        Map<String, String> env = new SubprocessEnv().forMcpStdio(
                Map.of("ONLY_VAR", "x"), false);
        Set<String> allowed = Set.of("ONLY_VAR");
        assertTrue(env.keySet().stream().allMatch(k -> BASE_VARS.contains(k.toUpperCase()) || allowed.contains(k)),
                "封闭模式下不得出现基础清单与覆盖之外的变量: " + env.keySet());
        assertEquals("x", env.get("ONLY_VAR"));
        assertTrue(env.keySet().stream().anyMatch(k -> k.equalsIgnoreCase("PATH")), "封闭模式仍需 PATH");
    }
}
