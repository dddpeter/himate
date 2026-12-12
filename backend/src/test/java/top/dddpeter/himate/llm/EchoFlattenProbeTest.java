package top.dddpeter.himate.llm;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * echo 压平探针：进程内 HttpServer 充当 OpenAI 兼容端点，LangChain4j 1.18
 * OpenAiChatModel 直发带 {@link ImageContent} 的 UserMessage，捕获实际出站请求体。
 *
 * <p>回答的问题（2026-12-12 飞书爆窗事故分诊）：base64 图片在 LangChain4j 出站序列化时
 * 到底变成 {@code {"type":"image_url","image_url":{"url":"data:..."}}} 的 multipart 结构，
 * 还是被压平成纯文本 base64 数字串？
 *
 * <p>结论写入本注释（实验后更新）：
 * <b>LangChain4j 1.18 出站序列化 ImageContent 为规范 multipart——未被压平。</b>
 * 实测出站体（target/echo-probe-body.json）：content 数组 = [text part, image_url part
 * （url=data:image/png;base64,..., detail=low）]。框架不是压平层。
 *
 * <p>2026-12-12 二次验证（真实行为探针 .trae/tmp/vision-probe.ps1）：对 agnes 真实端点发
 * 8x8 红 PNG + image_url 直注，模型答 "Red"、usage.image_tokens=64——<b>agnes 网关压平
 * 已修复且按 vision 计价</b>。落地：visionPassthrough 默认开启（pi 同款多模态直注，
 * ImageScale 图像域缩放兜底），个别仍压平的网关由档案显式关闭回退标签路线；
 * loadImage base64 文本工具已废除（164 万 token 乱码链路）。
 */
class EchoFlattenProbeTest {

    private HttpServer server;
    private final AtomicReference<String> capturedBody = new AtomicReference<>();

    /** 1x1 透明 PNG（合法最小图片，base64 ≈ 100 字符）。 */
    private static final String TINY_PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=";

    private static final String COMPLETION_RESPONSE = """
            {"id":"echo-1","object":"chat.completion","created":0,"model":"echo-model",
             "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""";

    @BeforeEach
    void startEchoServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", this::handleEcho);
        server.start();
    }

    @AfterEach
    void stopEchoServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    private void handleEcho(HttpExchange exchange) throws IOException {
        capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        byte[] resp = COMPLETION_RESPONSE.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, resp.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(resp);
        }
    }

    @Test
    void imageContentShouldLeaveLangchain4jAsImageUrlPart() throws IOException {
        ChatModel model = OpenAiChatModel.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                .apiKey("echo")
                .modelName("echo-model")
                .timeout(java.time.Duration.ofSeconds(10))
                .build();

        model.chat(UserMessage.builder()
                .addContent(TextContent.from("这张图里是什么？"))
                .addContent(ImageContent.from(
                        dev.langchain4j.data.image.Image.builder()
                                .base64Data(TINY_PNG_BASE64)
                                .mimeType("image/png")
                                .build()))
                .build());

        String body = capturedBody.get();
        assertNotNull(body, "echo 端点未收到请求");
        // 落盘供人工检查（target/ 下，不入库）
        Path dump = Path.of("target", "echo-probe-body.json");
        Files.createDirectories(dump.getParent());
        Files.writeString(dump, body);

        JSONObject json = JSONObject.parseObject(body);
        JSONArray messages = json.getJSONArray("messages");
        assertEquals(1, messages.size());
        JSONObject userMessage = messages.getJSONObject(0);
        assertEquals("user", userMessage.getString("role"));

        // 关键判据一：content 是结构化数组，含 image_url part
        JSONArray content = userMessage.getJSONArray("content");
        assertNotNull(content, "content 不是 multipart 数组 → 已被压平，body:\n" + body);
        boolean hasImageUrl = false;
        boolean hasText = false;
        for (int i = 0; i < content.size(); i++) {
            JSONObject part = content.getJSONObject(i);
            if ("image_url".equals(part.getString("type"))) {
                hasImageUrl = true;
                String url = part.getJSONObject("image_url").getString("url");
                assertTrue(url.startsWith("data:image/png;base64,"),
                        "image_url 不是 data URI: " + url);
            }
            if ("text".equals(part.getString("type"))) {
                hasText = true;
                String text = part.getString("text");
                assertFalse(text.contains("iVBORw0KGgo"),
                        "base64 泄漏进了 text part → 压平形态");
            }
        }
        assertTrue(hasImageUrl, "没有 image_url part，body:\n" + body);
        assertTrue(hasText, "文字 part 丢失，body:\n" + body);
    }
}
