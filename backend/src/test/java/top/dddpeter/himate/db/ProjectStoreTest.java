package top.dddpeter.himate.db;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Driver;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ProjectStore 单测（真实 SQLite）：CRUD、目录校验与归一化、env 序列化与钳制、
 * 删除项目解除会话归属、会话→项目反查。
 */
class ProjectStoreTest {

    @TempDir
    Path tempDir;

    private ProjectStore store() throws Exception {
        SimpleDriverDataSource ds = new SimpleDriverDataSource();
        ds.setDriverClass(Class.forName("org.sqlite.JDBC").asSubclass(Driver.class));
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("himate.db").toAbsolutePath());
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return new ProjectStore(jdbc, new ObjectMapper(), new SessionMetaStore(jdbc));
    }

    @Test
    void 创建与查询_默认空目录空env() throws Exception {
        ProjectStore store = store();
        ProjectStore.Project p = store.create("演示项目", null, null);
        assertTrue(p.id().startsWith("p"));
        assertEquals("演示项目", p.name());
        assertNull(p.dir());
        assertTrue(p.env().isEmpty());

        assertEquals(1, store.list().size());
        assertEquals(1, store.listWithCount().size());
        assertEquals(0L, ((Number) store.listWithCount().get(0).get("session_count")).longValue(),
                "新项目会话数为 0");
    }

    @Test
    void 目录校验与归一化() throws Exception {
        ProjectStore store = store();
        Path dir = Files.createDirectories(tempDir.resolve("work"));

        ProjectStore.Project p = store.create("proj", dir.toString(), null);
        assertEquals(dir.toRealPath().toString(), p.dir(), "目录归一化为真实绝对路径");

        // ~ 展开
        Path nested = Files.createDirectories(tempDir.resolve("nested"));
        ProjectStore.Project p2 = store.create("proj2", nested + "/", null);
        assertEquals(nested.toRealPath().toString(), p2.dir(), "尾部分隔符归一化");

        assertThrows(IllegalArgumentException.class, () -> store.create("bad", tempDir.resolve("ghost").toString(), null),
                "不存在的目录拒绝");
        Path file = Files.writeString(tempDir.resolve("plain.txt"), "x");
        assertThrows(IllegalArgumentException.class, () -> store.create("bad", file.toString(), null),
                "非目录拒绝");
        assertThrows(IllegalArgumentException.class, () -> store.create("  ", null, null), "空名称拒绝");
    }

    @Test
    void env序列化与钳制() throws Exception {
        ProjectStore store = store();
        ProjectStore.Project p = store.create("env-proj", null, Map.of("A", "1", "B", "2"));
        assertEquals("1", store.get(p.id()).env().get("A"));

        // 空键值被清洗
        ProjectStore.Project cleaned = store.create("clean", null,
                new java.util.LinkedHashMap<>(Map.of(" ", "x")));
        assertTrue(cleaned.env().isEmpty());

        // 超限拒绝
        assertThrows(IllegalArgumentException.class,
                () -> store.create("big", null, Map.of("K", "x".repeat(ProjectStore.MAX_ENV_JSON))),
                "env JSON 超限拒绝");

        // 空 env 存 NULL
        assertTrue(store.get(store.create("none", null, Map.of()).id()).env().isEmpty());
    }

    @Test
    void 更新与删除() throws Exception {
        ProjectStore store = store();
        Path dir = Files.createDirectories(tempDir.resolve("d1"));
        ProjectStore.Project p = store.create("proj", dir.toString(), Map.of("A", "1"));

        // 改名 + 清目录 + 清 env
        store.update(new ProjectStore.Project(p.id(), "新名", null, Map.of(),
                p.createdAt(), p.updatedAt()));
        ProjectStore.Project after = store.get(p.id());
        assertEquals("新名", after.name());
        assertNull(after.dir(), "目录已清除");
        assertTrue(after.env().isEmpty(), "env 已清除");

        // 删除项目
        store.delete(p.id());
        assertNull(store.get(p.id()));
    }

    @Test
    void 删除项目解除会话归属_会话保留() throws Exception {
        ProjectStore store = store();
        SessionMetaStore sessions = new SessionMetaStore(new JdbcTemplate(dataSource()));
        ProjectStore.Project p = store.create("proj", null, null);

        sessions.upsertSessionWithProject("s-1", "会话一", 1, 1, SessionMetaStore.TITLE_SOURCE_AUTO, p.id());
        sessions.upsertSession("s-2", "会话二", 2, 2);
        assertEquals(p.id(), sessions.projectOfSession("s-1"));
        assertNull(sessions.projectOfSession("s-2"));

        // 会话数随归属变化
        assertEquals(1L, ((Number) store.listWithCount().get(0).get("session_count")).longValue());

        store.delete(p.id());
        assertNull(sessions.projectOfSession("s-1"), "删除项目后会话回落未分组");
        assertNotNullSessionStillThere(sessions);
    }

    private void assertNotNullSessionStillThere(SessionMetaStore sessions) {
        List<Map<String, Object>> all = sessions.listSessions();
        assertEquals(2, all.size(), "删除项目不删会话");
        assertTrue(all.stream().anyMatch(r -> "s-1".equals(r.get("id"))));
    }

    @Test
    void 会话反查项目_含env与目录() throws Exception {
        ProjectStore store = store();
        Path dir = Files.createDirectories(tempDir.resolve("lookup"));
        ProjectStore.Project p = store.create("proj", dir.toString(), Map.of("K", "V"));
        SessionMetaStore sessions = new SessionMetaStore(new JdbcTemplate(dataSource()));
        sessions.upsertSessionWithProject("s-9", "会话", 1, 1, SessionMetaStore.TITLE_SOURCE_AUTO, p.id());

        ProjectStore.Project bound = store.projectOfSession("s-9");
        assertEquals(p.id(), bound.id());
        assertEquals(dir.toRealPath().toString(), bound.dir());
        assertEquals("V", bound.env().get("K"));
        assertNull(store.projectOfSession("s-none"), "未归属会话返回 null");
        assertFalse(store.existingDirs().isEmpty(), "existingDirs 返回现存项目目录");
    }

    private org.springframework.jdbc.datasource.SimpleDriverDataSource dataSource() throws Exception {
        SimpleDriverDataSource ds = new SimpleDriverDataSource();
        ds.setDriverClass(Class.forName("org.sqlite.JDBC").asSubclass(Driver.class));
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("himate.db").toAbsolutePath());
        return ds;
    }
}
