package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.SessionMetaStore;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 会话级 HITL 策略（PLAN-CAPABILITY-UPGRADES 五）：三档语义、白名单 sanitize、持久化。 */
class HitlPolicyServiceTest {

    @TempDir
    Path tempDir;

    private HitlPolicyService newService() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return new HitlPolicyService(new SessionMetaStore(jdbc));
    }

    @Test
    void 默认ask不bypass() {
        HitlPolicyService service = newService();
        assertFalse(service.bypass("s1", "executeCommand"));
        // 无会话上下文绝不 bypass
        assertFalse(service.bypass(null, "executeCommand"));
    }

    @Test
    void allowAllbypass一切工具() {
        HitlPolicyService service = newService();
        service.setPolicy("s1", "allow_all", null);
        assertTrue(service.bypass("s1", "executeCommand"));
        assertTrue(service.bypass("s1", "writeFile"));
    }

    @Test
    void allowTools按白名单bypass() {
        HitlPolicyService service = newService();
        service.setPolicy("s1", "allow_tools", List.of("executeCommand", " readFile "));
        assertTrue(service.bypass("s1", "executeCommand"));
        assertTrue(service.bypass("s1", "readFile")); // trim 生效
        assertFalse(service.bypass("s1", "writeFile"));
    }

    @Test
    void ask档清空白名单且持久化为空() {
        HitlPolicyService service = newService();
        service.setPolicy("s1", "allow_all", null);
        // 切回 ask：白名单语义清空
        service.setPolicy("s1", "ask", null);
        assertFalse(service.bypass("s1", "executeCommand"));
        assertEquals(HitlPolicyService.ASK, service.policyOf("s1").mode());
    }

    @Test
    void 白名单超限与超长拒绝() {
        HitlPolicyService service = newService();
        List<String> tooMany = new java.util.ArrayList<>();
        for (int i = 0; i < 65; i++) {
            tooMany.add("tool-" + i);
        }
        assertThrows(IllegalArgumentException.class, () -> service.setPolicy("s1", "allow_tools", tooMany));
        assertThrows(IllegalArgumentException.class,
                () -> service.setPolicy("s1", "allow_tools", List.of("x".repeat(129))));
    }

    @Test
    void 非法模式拒绝() {
        HitlPolicyService service = newService();
        assertThrows(IllegalArgumentException.class, () -> service.setPolicy("s1", "yolo", null));
        assertThrows(IllegalArgumentException.class, () -> service.setPolicy(null, "ask", null));
    }

    @Test
    void 策略跨实例持久化() {
        HitlPolicyService service = newService();
        service.setPolicy("s1", "allow_tools", List.of("executeCommand"));
        HitlPolicyService fresh = newService();
        assertTrue(fresh.bypass("s1", "executeCommand"));
        assertEquals(HitlPolicyService.ALLOW_TOOLS, fresh.policyOf("s1").mode());
    }
}
