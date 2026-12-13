package top.dddpeter.himate.service;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
/**
 * chatWithImage 注解压平回归契约（2026-12-13 实证根因）。
 *
 * <p>1.18.0 DefaultAiServices 对带 {@code @UserMessage} 的非 Content/List&lt;Content&gt; 参数
 * 会 toString() 压成文本模板——曾用 {@code @UserMessage UserMessage} 导致整条多模态消息压平成
 * 单 TextContent：base64 全文按文本计价（9blhng 会话发图轮 input 609263），且记忆里没有
 * image part，stripImageParts/evictImageParts 永远扫不到。修复后签名必须是
 * {@code @UserMessage List<Content>}，本测试把该形状钉进 AiServices 真实处理链，防回归。
 */
class ChatWithImageContentContractTest {

    /** 捕获出站请求的假模型。 */
    static class CapturingChatModel implements ChatModel {
        final List<ChatRequest> requests = new ArrayList<>();

        @Override
        public ChatResponse chat(ChatRequest request) {
            requests.add(request);
            return ChatResponse.builder().aiMessage(AiMessage.from("好的")).build();
        }
    }

    /** 与 HiMateAssistant/StreamingAssistant.chatWithImage 同构的最小接口（同注解同参数类型）。 */
    interface ImgAssistant {

        @SystemMessage("你是看图助手")
        String chatWithImage(@UserMessage List<Content> contents, @MemoryId Object sessionId);
    }

    @Test
    void listContent参数多模态原样进ChatRequest() {
        CapturingChatModel model = new CapturingChatModel();
        ImgAssistant assistant = assistantOf(model);

        // 复刻 buildMultimodalMessage 直注路线的产物形状：TextContent（含路径标签）+ ImageContent
        String b64 = Base64.getEncoder().encodeToString(new byte[] {(byte) 0xFF, (byte) 0xD8, 1, 2, 3});
        List<Content> contents = List.of(
                TextContent.from("请描述这张图片 [image:/x/a.jpg]"),
                ImageContent.from(dev.langchain4j.data.image.Image.builder()
                        .base64Data(b64).mimeType("image/jpeg").build()));

        assistant.chatWithImage(contents, "s1");

        assertEquals(1, model.requests.size());
        List<ChatMessage> messages = model.requests.get(0).messages();
        dev.langchain4j.data.message.UserMessage um =
                (dev.langchain4j.data.message.UserMessage) messages.get(messages.size() - 1);
        assertEquals(2, um.contents().size(), "多模态 contents 必须原样进请求（压平则只剩 1 条 TextContent）");
        assertInstanceOf(TextContent.class, um.contents().get(0));
        ImageContent image = assertInstanceOf(ImageContent.class, um.contents().get(1),
                "ImageContent 必须原样保留（toString 压平回归即此断言失败）");
        assertEquals(b64, image.image().base64Data());
    }

    @Test
    void 压平产物词汇不得出现在任何文本part() {
        CapturingChatModel model = new CapturingChatModel();
        ImgAssistant assistant = assistantOf(model);

        String b64 = Base64.getEncoder().encodeToString(new byte[] {(byte) 0xFF, (byte) 0xD8, 1, 2, 3});
        List<Content> contents = List.of(
                TextContent.from("这是什么图？"),
                ImageContent.from(dev.langchain4j.data.image.Image.builder()
                        .base64Data(b64).mimeType("image/jpeg").build()));

        assistant.chatWithImage(contents, "s2");

        dev.langchain4j.data.message.UserMessage um = (dev.langchain4j.data.message.UserMessage) model.requests.get(0).messages()
                .get(model.requests.get(0).messages().size() - 1);
        for (Content c : um.contents()) {
            if (c instanceof TextContent t) {
                // 压平时的 toString 文本含 Java 字段词汇：ImageContent { base64Data=..., detailLevel = LOW }
                assertFalse(t.text().contains("base64Data"), "文本 part 不得混入 toString 压平字样");
                assertFalse(t.text().contains("detailLevel"), "文本 part 不得混入 toString 压平字样");
                assertTrue(t.text().contains("这是什么图？"), "用户文本必须完整保留");
            }
        }
    }

    /** 带 ChatMemoryProvider 的最小装配（@MemoryId 必需）。 */
    private static ImgAssistant assistantOf(CapturingChatModel model) {
        return AiServices.builder(ImgAssistant.class)
                .chatModel(model)
                .chatMemoryProvider(memoryId ->
                        dev.langchain4j.memory.chat.MessageWindowChatMemory.builder()
                                .id(memoryId).maxMessages(10)
                                .chatMemoryStore(new InMemoryStore())
                                .build())
                .build();
    }

    /** 最小内存 store。 */
    static class InMemoryStore implements ChatMemoryStore {
        private final java.util.Map<Object, List<ChatMessage>> map = new java.util.HashMap<>();

        @Override
        public List<ChatMessage> getMessages(Object memoryId) {
            return new ArrayList<>(map.getOrDefault(memoryId, List.of()));
        }

        @Override
        public void updateMessages(Object memoryId, List<ChatMessage> messages) {
            map.put(memoryId, new ArrayList<>(messages));
        }

        @Override
        public void deleteMessages(Object memoryId) {
            map.remove(memoryId);
        }
    }
}
