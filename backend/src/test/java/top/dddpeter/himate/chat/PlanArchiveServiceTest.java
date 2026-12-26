package top.dddpeter.himate.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.dddpeter.himate.tools.ShellSettings;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * plan 模式计划自动存档（PLAN-PLAN-MODE-AUTOSAVE）：触发条件（plan 档 + 收尾标记 + 项目目录）
 * 与文件名/内容口径。
 */
class PlanArchiveServiceTest {

    @TempDir
    Path projectDir;

    private PlanArchiveService service(String mode) {
        ChatModeService modes = mock(ChatModeService.class);
        when(modes.turnModeOf(anyString())).thenReturn(mode);
        ShellSettings settings = mock(ShellSettings.class);
        when(settings.projectDirOfSession(anyString())).thenReturn(projectDir);
        return new PlanArchiveService(settings, modes);
    }

    private static String planBody() {
        return "# 测试计划标题\n\n" + "步骤一：做点事。\n".repeat(30) + "\n—— 计划结束 ——\n";
    }

    @Test
    void planModeWithMarkerArchivesFile() throws Exception {
        String path = service(ChatModeService.PLAN).archiveIfPlan("s1", planBody());
        assertNotNull(path, "plan 档 + 标记 + 项目目录应落盘");
        Path file = Path.of(path);
        assertTrue(Files.exists(file));
        assertTrue(file.getFileName().toString().startsWith("PLAN-"), file.toString());
        assertTrue(file.getFileName().toString().endsWith("-测试计划标题.md"), file.toString());
        String content = Files.readString(file);
        assertTrue(content.startsWith("# 测试计划标题"));
        assertFalse(content.contains(PlanArchiveService.PLAN_END_MARKER), "收尾标记不进存档正文");
        assertTrue(content.contains("session s1"));
    }

    @Test
    void nonPlanModeDoesNotArchive() {
        assertNull(service(ChatModeService.CRAFT).archiveIfPlan("s1", planBody()));
        assertNull(service(ChatModeService.ASK).archiveIfPlan("s1", planBody()));
    }

    @Test
    void noMarkerDoesNotArchive() {
        assertNull(service(ChatModeService.PLAN).archiveIfPlan("s1", "随便聊聊，没有收尾标记。"));
    }

    @Test
    void tooShortPlanDoesNotArchive() {
        assertNull(service(ChatModeService.PLAN).archiveIfPlan("s1", "# 小计划\n—— 计划结束 ——"));
    }

    @Test
    void noProjectDirDoesNotArchive() {
        ChatModeService modes = mock(ChatModeService.class);
        when(modes.turnModeOf(anyString())).thenReturn(ChatModeService.PLAN);
        ShellSettings settings = mock(ShellSettings.class);
        when(settings.projectDirOfSession(anyString())).thenReturn(null);
        assertNull(new PlanArchiveService(settings, modes).archiveIfPlan("s1", planBody()));
    }

    @Test
    void slugSanitizesIllegalChars() {
        assertEquals("a_b_c", PlanArchiveService.slugOf("# a/b\\c"));
        assertEquals("plan", PlanArchiveService.slugOf("   "));
        String longTitle = "#" + "长".repeat(50);
        assertEquals(30, PlanArchiveService.slugOf(longTitle).length(), "slug 截 30 字");
    }
}
