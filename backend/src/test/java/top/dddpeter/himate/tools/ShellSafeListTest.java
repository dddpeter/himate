package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;
import top.dddpeter.himate.db.SessionMetaStore;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ShellSafeList} 判定与持久化测试。核心红线：误判只能退回确认（无害），
 * 漏判才算事故——所以复合命令、重定向、命令替换、越家族动词全部从严判否。
 */
class ShellSafeListTest {

    private ShellSafeList list() {
        return new ShellSafeList(memoryStore());
    }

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

    // ==================== 基础放行 ====================

    @Test
    void POSIX只读命令放行() {
        ShellSafeList l = list();
        assertTrue(l.isSafe("ps aux", "sh"));
        assertTrue(l.isSafe("ls -la", "sh"));
        assertTrue(l.isSafe("df -h", "sh"));
        assertTrue(l.isSafe("cat /etc/hosts", "sh"));
    }

    @Test
    void 内容读取动词放行但写盘外传仍否决() {
        // 用户决策（2026-12-08）：cat/grep/type 等内容读取类纳入白名单（免确认读入对话上下文）；
        // 读后写盘（重定向）仍一票否决，堵住「读私钥再外传」的组合
        ShellSafeList l = list();
        assertTrue(l.isSafe("cat ~/.ssh/id_rsa", "sh"));
        assertTrue(l.isSafe("Get-Content secrets.txt", "powershell"));
        assertTrue(l.isSafe("type secrets.txt", "cmd"));
        assertFalse(l.isSafe("cat ~/.ssh/id_rsa > /tmp/leak", "sh"), "读后写盘必须退回确认");
    }

    @Test
    void 复合与管道逐段校验() {
        ShellSafeList l = list();
        assertTrue(l.isSafe("ps aux && df -h", "sh"), "两个白名单命令的复合应放行");
        assertTrue(l.isSafe("ps aux | grep java", "sh"), "只读管道应放行");
        assertFalse(l.isSafe("ps aux && curl http://example.com", "sh"), "混入非白名单动词应拒绝");
        assertTrue(l.isSafe("ps aux; ls", "sh"), "分号复合逐段校验，全段命中白名单即放行");
    }

    // ==================== 危险语法一票否决 ====================

    @Test
    void 重定向拒绝() {
        ShellSafeList l = list();
        assertFalse(l.isSafe("ps aux > /tmp/x", "sh"), "重定向可写任意路径，必须拒绝");
        assertFalse(l.isSafe("cat /etc/hosts >> /tmp/append", "sh"), "追加重定向同样拒绝");
        assertFalse(l.isSafe("Get-Content secret.txt > leak.txt", "powershell"), "PowerShell 重定向拒绝");
    }

    @Test
    void 命令替换拒绝() {
        ShellSafeList l = list();
        assertFalse(l.isSafe("ps $(date)", "sh"), "$() 可夹带任意命令");
        assertFalse(l.isSafe("ps `date`", "sh"), "反引号替换同样拒绝");
    }

    @Test
    void 提权前缀拒绝() {
        ShellSafeList l = list();
        assertFalse(l.isSafe("sudo ps", "sh"));
        assertFalse(l.isSafe("sudo ls /etc", "sh"));
    }

    @Test
    void 空段从严判否() {
        ShellSafeList l = list();
        assertFalse(l.isSafe("ps aux;", "sh"), "尾随分号产生空段，从严拒绝");
        assertFalse(l.isSafe("", "sh"));
        assertFalse(l.isSafe(null, "sh"));
        assertFalse(l.isSafe("ps aux", null));
    }

    // ==================== shell 家族分流 ====================

    @Test
    void 家族动词不跨表放行() {
        ShellSafeList l = list();
        assertTrue(l.isSafe("dir /w", "cmd"));
        assertFalse(l.isSafe("dir", "sh"), "cmd 动词不应在 POSIX 家族放行");
        assertTrue(l.isSafe("Get-Process -Name java", "powershell"));
        assertTrue(l.isSafe("get-process", "powershell"), "PowerShell 大小写不敏感");
        assertFalse(l.isSafe("ps aux", "powershell"), "POSIX 动词不应在 PowerShell 家族放行");
        assertFalse(l.isSafe("ps aux", "tcsh"), "未知家族一律不放行");
    }

    @Test
    void 内置动词表按家族可查询() {
        ShellSafeList l = list();
        assertTrue(l.builtinVerbs("sh").contains("ps"));
        assertTrue(l.builtinVerbs("powershell").contains("get-process"));
        assertTrue(l.builtinVerbs("cmd").contains("tasklist"));
        assertTrue(l.builtinVerbs("unknown").isEmpty());
    }

    // ==================== 用户扩展 ====================

    @Test
    void 用户扩展动词全家族生效且大小写归一() {
        ShellSafeList l = list();
        l.setExtras(List.of("MyInfo"));
        assertTrue(l.isSafe("myinfo --all", "sh"), "扩展动词应小写归一后全家族生效");
        assertEquals(List.of("myinfo"), l.extras());
    }

    @Test
    void 扩展动词清洗拒收非法串() {
        ShellSafeList l = list();
        assertThrows(IllegalArgumentException.class, () -> l.setExtras(List.of("a b")), "含空格拒收");
        assertThrows(IllegalArgumentException.class, () -> l.setExtras(List.of("ps;rm")), "含分号拒收");
        assertThrows(IllegalArgumentException.class, () -> l.setExtras(List.of("x".repeat(129))), "超长拒收");
    }

    @Test
    void 扩展动词数量超上限抛错() {
        ShellSafeList l = list();
        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i < 65; i++) {
            tooMany.add("verb" + i);
        }
        assertThrows(IllegalArgumentException.class, () -> l.setExtras(tooMany));
    }

    @Test
    void 扩展动词持久化往返() {
        SessionMetaStore store = memoryStore();
        ShellSafeList l = new ShellSafeList(store);
        l.setExtras(List.of("myinfo", "diag"));
        ShellSafeList reloaded = new ShellSafeList(store);
        assertEquals(List.of("myinfo", "diag"), reloaded.extras(), "重启后扩展动词应从 app_config 恢复");
        assertTrue(reloaded.isSafe("myinfo", "cmd"));
    }

    @Test
    void 损坏的存储值回退为空() {
        SessionMetaStore store = memoryStore();
        store.putConfig(ShellSafeList.KEY_EXTRA, "not-json");
        ShellSafeList l = new ShellSafeList(store);
        assertTrue(l.extras().isEmpty(), "损坏存储值应回退空表而非抛错");
    }
}
