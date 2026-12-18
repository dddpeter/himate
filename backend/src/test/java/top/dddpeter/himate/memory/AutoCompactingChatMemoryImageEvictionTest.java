package top.dddpeter.himate.memory;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 图片 base64 回收（只活一轮）：直注图片 UserMessage 的 ImageContent 会在本轮模型出结论
 * （AiMessage 进窗）或 provider 报超限（markContextOverflow）时被回收为路径标签，
 * 避免 base64 永久钉在保留区跨轮重放撑爆窗口。text part 里并存的 [image:path] 标签保留，
 * 模型可凭 path 调 loadImage 重新查看。
 */
class AutoCompactingChatMemoryImageEvictionTest {

    /** 构造一条带图片 part 的 UserMessage（text 里并存 [image:path] 标签，模拟直注路线）。 */
    private static UserMessage userWithImage(String text, String b64) {
        dev.langchain4j.data.image.Image img = dev.langchain4j.data.image.Image.builder()
                .base64Data(b64).mimeType("image/png").build();
        return UserMessage.builder().contents(List.of(TextContent.from(text), ImageContent.from(img))).build();
    }

    private static boolean hasImagePart(ChatMessage m) {
        if (!(m instanceof UserMessage um)) {
            return false;
        }
        return um.contents().stream().anyMatch(c -> c instanceof ImageContent);
    }

    private static boolean anyImage(List<ChatMessage> msgs) {
        return msgs.stream().anyMatch(AutoCompactingChatMemoryImageEvictionTest::hasImagePart);
    }

    /** 大阈值 + 不触发摘要的 supplier（折叠永不触发，回收是纯本地操作）。 */
    private static AutoCompactingChatMemory newMemory(List<ChatMessage> seed) {
        top.dddpeter.himate.model.ModelProfile profile = new top.dddpeter.himate.model.ModelProfile();
        UnaryOperator<AutoCompactingChatMemory.ModelProfileRef> supplier =
                ref -> new AutoCompactingChatMemory.ModelProfileRef(profile,
                        p -> { throw new IllegalStateException("本测试不应触发摘要"); },
                        p -> { throw new IllegalStateException("本测试不应触发摘要"); });
        AutoCompactingChatMemory m =
                new AutoCompactingChatMemory("img-test", supplier, 200_000, null, e -> { });
        m.bindStore(new AutoCompactingChatMemoryTest.InMemoryStore(seed));
        return m;
    }

    @Test
    void aiMessageEvictsPreviousImageParts() {
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        seed.add(userWithImage("看图 [image:/x/a.png]", "AAAA"));
        // 前轮模型已回一条纯文本结论
        seed.add(AiMessage.from("这是前一轮结论"));
        AutoCompactingChatMemory m = newMemory(seed);
        assertTrue(anyImage(m.messages()), "前置：前轮图片 part 仍在窗口");

        m.add(AiMessage.from("新一轮结论"));   // 新一轮模型出结论 → 回收前轮 image

        List<ChatMessage> msgs = m.messages();
        assertFalse(anyImage(msgs), "AiMessage 进窗后前轮 image part 应被回收");
        // 回收后标签仍在：模型凭 path 调 loadImage 可重新查看
        UserMessage rebuilt = msgs.stream().filter(x -> x instanceof UserMessage)
                .map(UserMessage.class::cast).findFirst().orElseThrow();
        assertTrue(rebuilt.singleText().contains("[image:/x/a.png]"), "回收后 [image:path] 标签须保留");
    }

    @Test
    void markContextOverflowEvictsImageParts() {
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        seed.add(userWithImage("看图 [image:/x/b.png]", "BBBB"));
        // 识别失败：还没出 AiMessage，image 就超窗了
        AutoCompactingChatMemory m = newMemory(seed);
        assertTrue(anyImage(m.messages()), "前置：图片 part 仍在窗口");

        m.markContextOverflow();   // provider 报超限 → 立即回收 image，不让下轮继续重放

        List<ChatMessage> msgs = m.messages();
        assertFalse(anyImage(msgs), "markContextOverflow 后 image part 应被回收");
        UserMessage rebuilt = msgs.stream().filter(x -> x instanceof UserMessage)
                .map(UserMessage.class::cast).findFirst().orElseThrow();
        assertTrue(rebuilt.singleText().contains("[image:/x/b.png]"), "回收后 [image:path] 标签须保留");
    }

    @Test
    void evictImagePartsNoopWhenNoImage() {
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        seed.add(UserMessage.from("纯文本问题"));
        seed.add(AiMessage.from("纯文本回答"));
        AutoCompactingChatMemory m = newMemory(seed);

        int evicted = m.evictImageParts();
        assertEquals(0, evicted, "无图应返回 0");
        assertEquals(3, m.messages().size(), "无图时窗口内容不变");
    }

    @Test
    void evictImagePartsIdempotent() {
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        seed.add(userWithImage("看图 [image:/x/c.png]", "CCCC"));
        AutoCompactingChatMemory m = newMemory(seed);

        int first = m.evictImageParts();
        int second = m.evictImageParts();
        assertEquals(1, first, "首次回收 1 张图");
        assertEquals(0, second, "已回收后无 image part 可回收（幂等）");
    }
    /** 中间轮（带工具调用请求的 AiMessage）不回收：同一回合调一次工具后第 2 轮仍要看图。 */
    @Test
    void toolCallAiMessageKeepsImageParts() {
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        seed.add(userWithImage("看图 [image:/x/a.png]", "AAAA"));
        AutoCompactingChatMemory m = newMemory(seed);

        m.add(AiMessage.from(ToolExecutionRequest.builder()
                .id("call_1").name("todoWrite").arguments("{}").build()));

        assertTrue(anyImage(m.messages()), "工具调用中间轮进窗不应回收 image part");

        m.add(AiMessage.from("终答"));   // 终答进窗 → 回收

        assertFalse(anyImage(m.messages()), "终答进窗后 image part 应被回收");
    }
}

