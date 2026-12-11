package top.dddpeter.himate.media.provider;

import static org.mockito.Mockito.mock;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.tools.StoragePathService;
import top.dddpeter.himate.media.MediaRequest;
import top.dddpeter.himate.media.MediaResult;
import top.dddpeter.himate.tools.FileStorageService;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * LocalPptProvider 大纲解析与渲染测试（stub ChatModel，临时目录落盘）。
 */
class LocalPptProviderTest {

    private static final String GOOD_OUTLINE = """
            ```json
            {"title":"AI Agent 趋势","slides":[{"title":"背景","bullets":["要点A","要点B","要点C"]}]}
            ```
            """;

    @TempDir
    Path tempDir;

    private ChatModel modelReturning(String reply) {
        return new ChatModel() {
            @Override
            public String chat(String userMessage) {
                return reply;
            }
        };
    }

    /** 构造被测 provider：默认档案返回 stub 模型（大纲生成走 resolveChatModel → 默认档案）。 */
    private LocalPptProvider providerReturning(String reply) {
        FileStorageService storage = new FileStorageService(new top.dddpeter.himate.tools.StoragePathService(org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), tempDir.toString()));
        top.dddpeter.himate.config.AiConfig aiConfig = org.mockito.Mockito.mock(top.dddpeter.himate.config.AiConfig.class);
        org.mockito.Mockito.when(aiConfig.defaultProfile()).thenReturn(new top.dddpeter.himate.model.ModelProfile());
        top.dddpeter.himate.config.ModelFactory modelFactory = org.mockito.Mockito.mock(top.dddpeter.himate.config.ModelFactory.class);
        org.mockito.Mockito.when(modelFactory.chatModelOf(org.mockito.ArgumentMatchers.any())).thenReturn(modelReturning(reply));
        return new LocalPptProvider(modelFactory, aiConfig, storage);
    }

    @Test
    void generateProducesValidPptx() throws Exception {
        LocalPptProvider provider = providerReturning(GOOD_OUTLINE);

        MediaResult result = provider.generate(new MediaRequest("AI Agent", null, java.util.Map.of()));

        assertTrue(result.success());
        assertEquals("ppt", result.mediaType());
        assertNotNull(result.localPath());
        Path pptx = tempDir.resolve(result.localPath());
        assertTrue(Files.size(pptx) > 1000, "应生成非空 pptx");
        // POI 生成的 OOXML 是 zip，魔数 'P''K'
        byte[] head = Files.readAllBytes(pptx);
        assertEquals('P', head[0]);
        assertEquals('K', head[1]);
    }

    @Test
    void generateDegradesOnBadOutline() {
        LocalPptProvider provider = providerReturning("抱歉，我无法输出 JSON");

        MediaResult result = provider.generate(new MediaRequest("任意主题", null, java.util.Map.of()));

        assertFalse(result.success());
        assertNotNull(result.errorMessage());
    }

    @Test
    void generateDegradesOnMissingSlides() {
        String noSlides = "{\"title\":\"只有标题\"}";
        LocalPptProvider provider = providerReturning(noSlides);

        MediaResult result = provider.generate(new MediaRequest("任意主题", null, java.util.Map.of()));

        assertFalse(result.success());
    }
}
