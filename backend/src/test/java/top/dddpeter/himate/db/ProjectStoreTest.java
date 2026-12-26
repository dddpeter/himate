package top.dddpeter.himate.db;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.db.DbConfig;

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
 * ProjectStore 单测（真实 SQLite）：CRUD、多目录校验与归一化去重、dirs_json 与旧 dir 列
 * 双向兼容、env 序列化与钳制、删除项目解除会话归属、会话→项目反查。
 */
class ProjectStoreTest {

    @TempDir
    Path tempDir;

    private ProjectStore store() throws Exception {
        return new ProjectStore(jdbc(), new ObjectMapper(), new SessionMetaStore(jdbc()));
    }

    private JdbcTemplate jdbc() throws Exception {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource());
        DbConfig.initSchema(jdbc);
        return jdbc;
    }

    private org.springframework.jdbc.datasource.SimpleDriverDataSource dataSource() throws Exception {
        SimpleDriverDataSource ds = new SimpleDriverDataSource();
        ds.setDriverClass(Class.forName("org.sqlite.JDBC").asSubclass(Driver.class));
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("himate.db").toAbsolutePath());
        return ds;
    }

    @Test
    void 创建与查询_默认空目录空env() throws Exception {
        ProjectStore store = store();
        ProjectStore.Project p = store.create("演示项目", null, null);
        assertTrue(p.id().startsWith("p"));
        assertEquals("演示项目", p.name());
        assertTrue(p.dirs().isEmpty(), "无目录=纯分组");
        assertNull(p.primaryDir());
        assertTrue(p.env().isEmpty());

        assertEquals(1, store.list().size());
        assertEquals(0L, ((Number) store.listWithCount().get(0).get("session_count")).longValue(),
                "新项目会话数为 0");
    }

    @Test
    void 信任门_新建默认信任_可收紧可恢复() throws Exception {
        ProjectStore store = store();
        ProjectStore.Project p = store.create("信任项目", null, null);
        assertTrue(store.isTrusted(p.id()), "新建项目默认信任（列 DEFAULT 1）");

        store.setTrusted(p.id(), false);
        assertFalse(store.isTrusted(p.id()), "收紧后未信任");

        store.setTrusted(p.id(), true);
        assertTrue(store.isTrusted(p.id()), "可重新信任");
    }

    @Test
    void 多目录校验_归一化去重_主目录为第一个() throws Exception {
        ProjectStore store = store();
        Path d1 = Files.createDirectories(tempDir.resolve("work1"));
        Path d2 = Files.createDirectories(tempDir.resolve("work2"));
        Path nested = Files.createDirectories(tempDir.resolve("work1").resolve("nested"));

        ProjectStore.Project p = store.create("multi",
                List.of(d1.toString(), d2 + "/", nested.toString(), d1.toString()), null);
        assertEquals(List.of(d1.toRealPath().toString(), d2.toRealPath().toString(),
                        nested.toRealPath().toString()),
                p.dirs(), "逐个归一化为真实路径并去重（保持首次出现顺序）");
        assertEquals(d1.toRealPath().toString(), p.primaryDir(), "第一个目录是主目录");

        // 上限与非法项
        assertThrows(IllegalArgumentException.class,
                () -> store.create("bad", List.of(tempDir.resolve("ghost").toString()), null),
                "不存在的目录拒绝");
        Path file = Files.writeString(tempDir.resolve("plain.txt"), "x");
        assertThrows(IllegalArgumentException.class,
                () -> store.create("bad", List.of(file.toString()), null), "非目录拒绝");
        assertThrows(IllegalArgumentException.class,
                () -> store.create("bad", java.util.stream.IntStream.rangeClosed(1, 21)
                        .mapToObj(i -> d1.toString()).toList(), null), "超过目录数上限拒绝");
    }

    @Test
    void 旧dir列回退读取_新写入双列同步() throws Exception {
        ProjectStore store = store();
        Path dir = Files.createDirectories(tempDir.resolve("legacy"));
        // 模拟旧版只写 dir 列（无 dirs_json）
        store.get(store.create("legacy-proj", List.of(dir.toString()), null).id());
        var jdbc = new JdbcTemplate(dataSource());
        jdbc.update("UPDATE projects SET dirs_json = NULL WHERE name = 'legacy-proj'");

        ProjectStore.Project read = store.get(store.list().get(0).id());
        assertEquals(List.of(dir.toRealPath().toString()), read.dirs(), "dirs_json 缺失回退旧 dir 列");

        // 新写入：dirs_json 与 dir（主目录）双列同步
        Path d2 = Files.createDirectories(tempDir.resolve("second"));
        store.update(new ProjectStore.Project(read.id(), read.name(),
                List.of(dir.toString(), d2.toString()), read.env(), read.createdAt(), read.updatedAt()));
        Map<String, Object> row = jdbc.queryForList(
                "SELECT dir, dirs_json FROM projects WHERE id = ?", read.id()).get(0);
        assertEquals(dir.toRealPath().toString(), row.get("dir"), "旧 dir 列同步为主目录");
        // dirs_json 是 JSON 数组（路径反斜杠转义），解析后比对完整清单
        com.fasterxml.jackson.databind.JsonNode savedDirs =
                new ObjectMapper().readTree((String) row.get("dirs_json"));
        List<String> saved = new java.util.ArrayList<>();
        savedDirs.forEach(n -> saved.add(n.asText()));
        assertEquals(List.of(dir.toRealPath().toString(), d2.toRealPath().toString()), saved,
                "dirs_json 存完整清单");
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
        ProjectStore.Project p = store.create("proj", List.of(dir.toString()), Map.of("A", "1"));

        // 改名 + 清目录 + 清 env
        store.update(new ProjectStore.Project(p.id(), "新名", List.of(), Map.of(),
                p.createdAt(), p.updatedAt()));
        ProjectStore.Project after = store.get(p.id());
        assertEquals("新名", after.name());
        assertTrue(after.dirs().isEmpty(), "目录已清除");
        assertTrue(after.env().isEmpty(), "env 已清除");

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

        assertEquals(1L, ((Number) store.listWithCount().get(0).get("session_count")).longValue());

        store.delete(p.id());
        assertNull(sessions.projectOfSession("s-1"), "删除项目后会话回落未分组");
        List<Map<String, Object>> all = sessions.listSessions();
        assertEquals(2, all.size(), "删除项目不删会话");
        assertTrue(all.stream().anyMatch(r -> "s-1".equals(r.get("id"))));
    }

    @Test
    void 会话反查项目_含多目录与env() throws Exception {
        ProjectStore store = store();
        Path d1 = Files.createDirectories(tempDir.resolve("lookup1"));
        Path d2 = Files.createDirectories(tempDir.resolve("lookup2"));
        ProjectStore.Project p = store.create("proj", List.of(d1.toString(), d2.toString()), Map.of("K", "V"));
        SessionMetaStore sessions = new SessionMetaStore(new JdbcTemplate(dataSource()));
        sessions.upsertSessionWithProject("s-9", "会话", 1, 1, SessionMetaStore.TITLE_SOURCE_AUTO, p.id());

        ProjectStore.Project bound = store.projectOfSession("s-9");
        assertEquals(p.id(), bound.id());
        assertEquals(2, bound.dirs().size());
        assertEquals(d1.toRealPath().toString(), bound.primaryDir(), "主目录=第一个");
        assertEquals("V", bound.env().get("K"));
        assertNull(store.projectOfSession("s-none"), "未归属会话返回 null");
        assertFalse(store.existingDirs().isEmpty(), "existingDirs 返回全部现存项目目录");
        assertEquals(2, store.existingDirs().size(), "两个目录都并入允许目录");
    }
}
