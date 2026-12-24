package top.dddpeter.himate.service;

import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;
import top.dddpeter.himate.config.AiConfig;
import top.dddpeter.himate.config.ModelFactory;
import top.dddpeter.himate.model.ModelProfile;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * GitCommitMessageService 单测：清洗/提示词是纯函数；生成链路用 mock 模型验证
 * 成功回填与三条失败分支（无默认档案 / 暂存区为空 / 模型吐空）。
 */
class GitCommitMessageServiceTest {

    @Test
    void cleanStripsCodeFenceAndPrefix() {
        assertEquals("feat(git): 生成提交信息", GitCommitMessageService.clean("```\nfeat(git): 生成提交信息\n```"));
        assertEquals("fix(panel): 修一个 bug", GitCommitMessageService.clean("提交信息：fix(panel): 修一个 bug"));
        assertEquals("docs: 更新说明", GitCommitMessageService.clean("\"docs: 更新说明\""));
        assertEquals("", GitCommitMessageService.clean(null));
    }

    @Test
    void trimDiffCapsLongText() {
        String longDiff = "+".repeat(7000);
        String out = GitCommitMessageService.trimDiff(longDiff);
        assertTrue(out.length() < longDiff.length(), "应当截断");
        assertTrue(out.contains("（diff 已截断）"), out);
        assertEquals("abc", GitCommitMessageService.trimDiff("abc"));
        assertEquals("", GitCommitMessageService.trimDiff(null));
    }

    @Test
    void promptIncludesFilesAndDiff() {
        String p = GitCommitMessageService.prompt("main", List.of("M a.txt", "A b.txt"), "+hello");
        assertTrue(p.contains("M a.txt"), p);
        assertTrue(p.contains("+hello"), p);
        assertTrue(p.contains("main"), p);
    }

    @Test
    void generateFailsClosedWithoutDefaultProfile() {
        AiConfig ai = mock(AiConfig.class);
        when(ai.defaultProfile()).thenReturn(null);
        GitCommitMessageService svc = new GitCommitMessageService(
                mock(GitPanelService.class), ai, mock(ModelFactory.class));
        Map<String, Object> out = svc.generate(null, null);
        assertEquals(false, out.get("ok"));
        assertTrue(String.valueOf(out.get("error")).contains("默认模型档案"), String.valueOf(out.get("error")));
    }

    @Test
    void generateFailsOnEmptyStaged() {
        AiConfig ai = mock(AiConfig.class);
        when(ai.defaultProfile()).thenReturn(mock(ModelProfile.class));
        GitPanelService panel = mock(GitPanelService.class);
        when(panel.stagedContext(any(), any()))
                .thenReturn(new GitPanelService.StagedContext(null, "main", List.of(), ""));
        GitCommitMessageService svc = new GitCommitMessageService(panel, ai, mock(ModelFactory.class));
        Map<String, Object> out = svc.generate(null, "s1");
        assertEquals(false, out.get("ok"));
        assertTrue(String.valueOf(out.get("error")).contains("暂存区为空"), String.valueOf(out.get("error")));
    }

    @Test
    void generateReturnsCleanedModelMessage() {
        AiConfig ai = mock(AiConfig.class);
        ModelProfile profile = mock(ModelProfile.class);
        when(ai.defaultProfile()).thenReturn(profile);
        GitPanelService panel = mock(GitPanelService.class);
        when(panel.stagedContext(any(), any()))
                .thenReturn(new GitPanelService.StagedContext(null, "main", List.of("M a.txt"), "+hello"));
        ModelFactory factory = mock(ModelFactory.class);
        ChatModel model = mock(ChatModel.class);
        when(factory.chatModelOf(profile, "none")).thenReturn(model);
        when(model.chat(anyString())).thenReturn("```\nfeat(git): 自动生成提交信息\n```");

        GitCommitMessageService svc = new GitCommitMessageService(panel, ai, factory);
        Map<String, Object> out = svc.generate(null, "s1");
        assertEquals(true, out.get("ok"), out.toString());
        assertEquals("feat(git): 自动生成提交信息", out.get("message"));
    }

    @Test
    void generateFailsWhenModelReturnsBlank() {
        AiConfig ai = mock(AiConfig.class);
        ModelProfile profile = mock(ModelProfile.class);
        when(ai.defaultProfile()).thenReturn(profile);
        GitPanelService panel = mock(GitPanelService.class);
        when(panel.stagedContext(any(), any()))
                .thenReturn(new GitPanelService.StagedContext(null, "main", List.of("M a.txt"), "+hello"));
        ModelFactory factory = mock(ModelFactory.class);
        ChatModel model = mock(ChatModel.class);
        when(factory.chatModelOf(profile, "none")).thenReturn(model);
        when(model.chat(anyString())).thenReturn("   ");

        GitCommitMessageService svc = new GitCommitMessageService(panel, ai, factory);
        Map<String, Object> out = svc.generate(null, "s1");
        assertEquals(false, out.get("ok"));
        assertTrue(String.valueOf(out.get("error")).contains("没有返回可用内容"), String.valueOf(out.get("error")));
    }
}
