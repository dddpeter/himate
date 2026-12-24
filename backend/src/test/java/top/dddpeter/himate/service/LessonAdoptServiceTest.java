package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.mock.env.MockEnvironment;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.LessonPendingStore;
import top.dddpeter.himate.db.ProjectStore;
import top.dddpeter.himate.memory.UserMemoryStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 教训候选采纳落盘单测（PLAN-LESSON-CONFIRM-LITE）：分级落盘（project 落
 * docs/lessons + AGENTS 指针行；global 落 MEMORY.md 追加）、无归属项目降级
 * global、状态流转幂等、project 正文写失败保持 PENDING、指针行失败不伤正文。
 */
class LessonAdoptServiceTest {

    @TempDir
    Path tempDir;

    // ==================== 设施 ====================

    private JdbcTemplate newJdbc() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve(UUID.randomUUID() + ".db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return jdbc;
    }

    /** UserMemoryStore 直连 tempDir（.himate 目录语义）。 */
    private UserMemoryStore newMemoryStore() {
        return new UserMemoryStore(new MockEnvironment() {
            @Override
            public String getProperty(String key) {
                return "user.home".equals(key) ? tempDir.toString() : null;
            }
        });
    }

    /** projectStore mock：指定 primaryDir。 */
    private ProjectStore projectStoreOf(String primaryDir) {
        ProjectStore store = Mockito.mock(ProjectStore.class);
        Mockito.when(store.projectOfSession(Mockito.anyString())).thenReturn(
                primaryDir == null ? null
                        : new ProjectStore.Project("p1", "测试项目", List.of(primaryDir), Map.of(), 1L, 1L));
        return store;
    }

    private long insertCandidate(LessonPendingStore store, String sessionId, String scope, String title) {
        store.insert(sessionId, null, scope, title, "正文：触发场景与正确做法。", 0.8, "[1,2]");
        List<Map<String, Object>> rows = store.listPending(sessionId);
        return ((Number) rows.get(rows.size() - 1).get("id")).longValue();
    }

    // ==================== project 落盘 ====================

    @Test
    void 采纳project候选_落docs目录与AGENTS指针行() throws Exception {
        var jdbc = newJdbc();
        var pending = new LessonPendingStore(jdbc);
        Path root = tempDir.resolve("proj");
        LessonAdoptService svc = new LessonAdoptService(pending, projectStoreOf(root.toString()),
                newMemoryStore());
        long id = insertCandidate(pending, "s1", "project", "别用 editFileBatch 改多处");

        String outcome = svc.adopt(id, null);
        assertNotNull(outcome);
        // Windows 反斜杠路径，分开判目录段而非整段 contains
        assertTrue(outcome.contains("docs"), "落盘位置应含 docs: " + outcome);
        assertTrue(outcome.contains("lessons"), "落盘位置应含 lessons: " + outcome);
        // 月份前缀文件名 + 正文 + 状态流转
        try (var stream = Files.list(root.resolve("docs/lessons"))) {
            assertTrue(stream.findFirst().isPresent(), "教训文件应存在");
        }
        String file = Files.readString(Files.list(root.resolve("docs/lessons")).findFirst().orElseThrow(),
                StandardCharsets.UTF_8);
        assertTrue(file.contains("别用 editFileBatch 改多处"), "正文应含标题");
        assertTrue(file.contains("触发场景与正确做法"), "正文应含 body");
        String agents = Files.readString(root.resolve("AGENTS.md"), StandardCharsets.UTF_8);
        assertTrue(agents.contains("docs/lessons/"), "AGENTS.md 应有指针行");
        assertEquals(1, agents.split("docs/lessons/", -1).length - 1, "指针行只追加一次");
        assertEquals("ADOPTED", String.valueOf(pending.findById(id).get("status")));
    }

    @Test
    void 采纳project候选_无归属项目降级global() throws Exception {
        var jdbc = newJdbc();
        var pending = new LessonPendingStore(jdbc);
        UserMemoryStore memory = newMemoryStore();
        LessonAdoptService svc = new LessonAdoptService(pending, projectStoreOf(null), memory);
        long id = insertCandidate(pending, "s2", "project", "压缩长方法前先算行数");

        String outcome = svc.adopt(id, null);
        assertTrue(outcome.contains("降级"), "无归属项目应降级 global: " + outcome);
        assertTrue(memory.readMemory().contains("压缩长方法前先算行数"), "应落 MEMORY.md");
        // 降级后落库 scope 修正为 global
        assertEquals("global", String.valueOf(pending.findById(id).get("scope")));
    }

    // ==================== global 落盘 ====================

    @Test
    void 采纳global候选_追加MEMORY并流转状态() throws Exception {
        var jdbc = newJdbc();
        var pending = new LessonPendingStore(jdbc);
        UserMemoryStore memory = newMemoryStore();
        LessonAdoptService svc = new LessonAdoptService(pending, projectStoreOf(null), memory);
        long id = insertCandidate(pending, "s3", "global", "跨项目环境事实记 MEMORY");

        String outcome = svc.adopt(id, null);
        assertTrue(outcome.contains("MEMORY.md"));
        String memoryText = memory.readMemory();
        assertTrue(memoryText.contains("跨项目环境事实记 MEMORY"));
        assertTrue(memoryText.contains("【教训】"), "条目应带【教训】前缀标识");
        assertEquals("ADOPTED", String.valueOf(pending.findById(id).get("status")));
    }

    // ==================== 幂等与失败语义 ====================

    @Test
    void 重复采纳与重复丢弃幂等() {
        var jdbc = newJdbc();
        var pending = new LessonPendingStore(jdbc);
        LessonAdoptService svc = new LessonAdoptService(pending, projectStoreOf(null), newMemoryStore());
        long id = insertCandidate(pending, "s4", "global", "幂等验证教训");
        svc.adopt(id, null);
        // 二次采纳：候选已 ADOPTED → null（不重复落盘）
        assertNull(svc.adopt(id, null), "已采纳候选二次调用应返 null");
        assertFalse(svc.discard(id), "已采纳候选不可再丢弃");
    }

    @Test
    void 丢弃候选_状态流转DISCARDED() {
        var jdbc = newJdbc();
        var pending = new LessonPendingStore(jdbc);
        LessonAdoptService svc = new LessonAdoptService(pending, projectStoreOf(null), newMemoryStore());
        long id = insertCandidate(pending, "s5", "global", "该被丢弃的教训");
        assertTrue(svc.discard(id));
        assertFalse(svc.discard(id), "二次丢弃幂等返 false");
        assertEquals("DISCARDED", String.valueOf(pending.findById(id).get("status")));
        // 丢弃后再采纳：非 PENDING 拒绝
        assertNull(svc.adopt(id, null));
    }

    @Test
    void project正文写失败_候选保持PENDING可重试() throws Exception {
        var jdbc = newJdbc();
        var pending = new LessonPendingStore(jdbc);
        // 造一个「路径被普通文件占住」的场景：createDirectories 在所有平台都必然失败
        // （原实现用不存在的盘符 Q:\，那是 Windows 专有语义——Linux 上它是合法相对路径，
        //  反而会真的建目录写成功，用例失去意义且在仓库里留下垃圾目录）
        Path blocker = tempDir.resolve("blocker-file");
        Files.writeString(blocker, "not a directory", StandardCharsets.UTF_8);
        LessonAdoptService svc = new LessonAdoptService(pending,
                projectStoreOf(blocker.resolve("sub").toString()), newMemoryStore());
        long id = insertCandidate(pending, "s6", "project", "失败重试教训");
        assertThrows(IllegalStateException.class, () -> svc.adopt(id, null),
                "正文写失败应抛异常保持 PENDING");
        assertEquals("PENDING", String.valueOf(pending.findById(id).get("status")),
                "失败后候选必须保持 PENDING 供重试");
        // 反证：确实什么都没写出去（不是「写了但没报错」）
        assertFalse(Files.exists(blocker.resolve("sub")), "失败路径不应留下任何目录");
    }

    // ==================== 工具函数 ====================

    @Test
    void slug与正文格式() {
        assertEquals("lesson", LessonAdoptService.slug(null));
        assertEquals("a-b-c-d", LessonAdoptService.slug("a b/c:d"));
        assertEquals(24, LessonAdoptService.slug("超长标题".repeat(10)).length());
        String body = LessonAdoptService.lessonBody("标题", "正文");
        assertTrue(body.startsWith("# 标题"));
        assertTrue(body.contains("正文"));
        assertTrue(body.contains("教训确认卡"));
    }
}
