package com.example.digitalemployee.media.provider;

import com.example.digitalemployee.media.MediaRequest;
import com.example.digitalemployee.media.MediaResult;
import com.example.digitalemployee.tools.FileStorageService;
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

    @Test
    void generateProducesValidPptx() throws Exception {
        FileStorageService storage = new FileStorageService(tempDir.toString());
        LocalPptProvider provider = new LocalPptProvider(modelReturning(GOOD_OUTLINE), storage);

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
        FileStorageService storage = new FileStorageService(tempDir.toString());
        LocalPptProvider provider = new LocalPptProvider(modelReturning("抱歉，我无法输出 JSON"), storage);

        MediaResult result = provider.generate(new MediaRequest("任意主题", null, java.util.Map.of()));

        assertFalse(result.success());
        assertNotNull(result.errorMessage());
    }

    @Test
    void generateDegradesOnMissingSlides() {
        FileStorageService storage = new FileStorageService(tempDir.toString());
        String noSlides = "{\"title\":\"只有标题\"}";
        LocalPptProvider provider = new LocalPptProvider(modelReturning(noSlides), storage);

        MediaResult result = provider.generate(new MediaRequest("任意主题", null, java.util.Map.of()));

        assertFalse(result.success());
    }
}
