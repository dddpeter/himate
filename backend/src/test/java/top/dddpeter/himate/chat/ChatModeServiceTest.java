package top.dddpeter.himate.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.SessionMetaStore;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 会话级对话模式（PLAN-CAPABILITY-UPGRADES 二）：粘滞持久化、非法值回落、只读判定。 */
class ChatModeServiceTest {

    @TempDir
    Path tempDir;

    private ChatModeService newService() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return new ChatModeService(new SessionMetaStore(jdbc));
    }

    @Test
    void 默认craft且只读判定() {
        ChatModeService service = newService();
        assertEquals(ChatModeService.CRAFT, service.modeOf("s1"));
        assertFalse(service.readOnly("s1"));
        // 无会话上下文按 craft 放行
        assertFalse(service.readOnly(null));
    }

    @Test
    void 设置粘滞并持久化() {
        ChatModeService service = newService();
        service.setMode("s1", "ask");
        assertEquals(ChatModeService.ASK, service.modeOf("s1"));
        assertTrue(service.readOnly("s1"));

        // 新实例（模拟重启）从库里恢复粘滞值
        ChatModeService fresh = newService();
        assertEquals(ChatModeService.ASK, fresh.modeOf("s1"));
    }

    @Test
    void 非法模式拒绝且粘滞不变() {
        ChatModeService service = newService();
        service.setMode("s1", "plan");
        assertThrows(IllegalArgumentException.class, () -> service.setMode("s1", "yolo"));
        assertEquals(ChatModeService.PLAN, service.modeOf("s1"));
    }

    @Test
    void 空会话id拒绝设置() {
        ChatModeService service = newService();
        assertThrows(IllegalArgumentException.class, () -> service.setMode(null, "ask"));
        assertThrows(IllegalArgumentException.class, () -> service.setMode(" ", "ask"));
    }

    @Test
    void 拒绝文案带模式名() {
        ChatModeService service = newService();
        service.setMode("s1", "plan");
        String denial = service.denial("s1", "写入文件 d:/x.txt");
        assertTrue(denial.contains("plan"));
        assertTrue(denial.contains("写入文件 d:/x.txt"));
    }
}
