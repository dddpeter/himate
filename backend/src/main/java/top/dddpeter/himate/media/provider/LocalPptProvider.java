package top.dddpeter.himate.media.provider;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import top.dddpeter.himate.media.MediaCapability;
import top.dddpeter.himate.media.MediaProvider;
import top.dddpeter.himate.media.MediaRequest;
import top.dddpeter.himate.media.MediaResult;
import top.dddpeter.himate.tools.FileStorageService;
import dev.langchain4j.model.chat.ChatModel;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextBox;
import org.apache.poi.xslf.usermodel.XSLFTextParagraph;
import org.apache.poi.xslf.usermodel.XSLFTextRun;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Rectangle;
import java.util.List;
import java.util.Set;

/**
 * 本地 PPT 生成 Provider：LLM 生成大纲 → Apache POI 渲染 .pptx。
 *
 * <p>纯本地实现，无外部凭证依赖。失败链路：大纲解析失败 → 降级返回 Markdown 大纲文本。
 */
@Component
public class LocalPptProvider implements MediaProvider {

    private static final Logger log = LoggerFactory.getLogger(LocalPptProvider.class);
    private static final String NAME = "local-ppt";
    /** 每页最多 bullet 数，防止溢出。 */
    private static final int MAX_BULLETS = 6;

    private final top.dddpeter.himate.config.ModelFactory modelFactory;
    private final top.dddpeter.himate.config.AiConfig aiConfig;
    private final FileStorageService storage;
    private final top.dddpeter.himate.service.LlmOutputParser llmOutputParser =
            new top.dddpeter.himate.service.LlmOutputParser();

    public LocalPptProvider(top.dddpeter.himate.config.ModelFactory modelFactory,
                            top.dddpeter.himate.config.AiConfig aiConfig,
                            FileStorageService storage) {
        this.modelFactory = modelFactory;
        this.aiConfig = aiConfig;
        this.storage = storage;
    }

    @Override
    public String name() {
        return NAME;
    }

    /** 解析当前默认档案的模型；DB 无默认档案时 demo 兜底。 */
    private ChatModel resolveChatModel() {
        var def = aiConfig.defaultProfile();
        return def != null ? modelFactory.chatModelOf(def) : aiConfig.demoChatModel();
    }

    @Override
    public Set<MediaCapability> capabilities() {
        return Set.of(MediaCapability.PPT);
    }

    @Override
    public MediaResult generate(MediaRequest request) {
        String topic = request.prompt();
        log.debug("PPT 生成开始: {}", topic);
        try {
            // 大纲生成走当前默认档案（DB 指针），缺失时 demo 兜底
            ChatModel chatModel = resolveChatModel();
            String outlineJson = chatModel.chat(outlinePrompt(topic));
            JSONObject outline = parseOutline(outlineJson);
            byte[] pptx = render(outline);
            String filename = storage.store(pptx, ".pptx");
            log.debug("PPT 生成完成: {} → {}", topic, filename);
            return new MediaResult(true, null, filename, "ppt", NAME, null);
        } catch (Exception e) {
            log.warn("PPT 生成失败: {}", e.getMessage());
            return MediaResult.error(NAME, "PPT 生成失败: " + e.getMessage());
        }
    }

    private String outlinePrompt(String topic) {
        return "请为主题《" + topic + "》生成 PPT 大纲。只输出 JSON，不要任何其他文字，格式：\n"
                + "{\"title\":\"演示文稿标题\",\"slides\":[{\"title\":\"页标题\",\"bullets\":[\"要点1\",\"要点2\"]}]}\n"
                + "要求：5-8 页；每页 3-" + MAX_BULLETS + " 个要点；每个要点不超过 30 字；内容专业凝练。";
    }

    /** 解析 LLM 大纲（统一走 LlmOutputParser 多级回退），并对数值边界做 clamp（Hello-Agents 15.3.2）。 */
    private JSONObject parseOutline(String raw) {
        JSONObject obj = llmOutputParser.parseLlmJson(raw);
        if (obj == null) {
            throw new IllegalArgumentException("大纲无 JSON 结构");
        }
        JSONArray slides = obj.getJSONArray("slides");
        if (slides == null || slides.isEmpty()) {
            throw new IllegalArgumentException("大纲缺少 slides");
        }
        // slides 数量上限钳制到 12（LLM 偶发输出超长大纲，渲染与时长失控）；不放大下限——
        // 数组只能截断不能凭空补齐，单页大纲照样可渲染
        int clampedCount = Math.min(slides.size(), 12);
        if (clampedCount != slides.size()) {
            JSONArray kept = new JSONArray();
            for (int i = 0; i < clampedCount; i++) {
                kept.add(slides.getJSONObject(i));
            }
            obj.put("slides", kept);
            log.debug("slides 数量钳制: {} → {}", slides.size(), clampedCount);
        }
        return obj;
    }

    /** POI 渲染：16:9，标题页 + 内容页，统一简洁样式。 */
    private byte[] render(JSONObject outline) throws Exception {
        try (XMLSlideShow ppt = new XMLSlideShow();
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream()) {
            ppt.setPageSize(new Dimension(960, 540));
            renderTitleSlide(ppt, outline.getString("title"));
            JSONArray slides = outline.getJSONArray("slides");
            for (int i = 0; i < slides.size(); i++) {
                renderContentSlide(ppt, slides.getJSONObject(i));
            }
            ppt.write(bos);
            return bos.toByteArray();
        }
    }

    private void renderTitleSlide(XMLSlideShow ppt, String title) {
        XSLFSlide slide = ppt.createSlide();
        XSLFTextBox box = slide.createTextBox();
        box.setAnchor(new Rectangle(120, 200, 720, 140));
        XSLFTextRun run = box.addNewTextParagraph().addNewTextRun();
        run.setText(title == null ? "演示文稿" : title);
        run.setFontSize(40.0);
        run.setBold(true);
        run.setFontColor(new Color(31, 78, 121));
    }

    private void renderContentSlide(XMLSlideShow ppt, JSONObject slideObj) {
        XSLFSlide slide = ppt.createSlide();
        XSLFTextBox titleBox = slide.createTextBox();
        titleBox.setAnchor(new Rectangle(80, 50, 800, 60));
        XSLFTextRun titleRun = titleBox.addNewTextParagraph().addNewTextRun();
        titleRun.setText(slideObj.getString("title"));
        titleRun.setFontSize(28.0);
        titleRun.setBold(true);
        titleRun.setFontColor(new Color(31, 78, 121));

        List<String> bullets = slideObj.getJSONArray("bullets").toJavaList(String.class);
        // 每条 bullet 文本钳制到 60 字符（防溢出版面）
        XSLFTextBox bodyBox = slide.createTextBox();
        bodyBox.setAnchor(new Rectangle(100, 140, 760, 360));
        int count = Math.min(bullets.size(), MAX_BULLETS);
        for (int i = 0; i < count; i++) {
            XSLFTextParagraph p = bodyBox.addNewTextParagraph();
            p.setBullet(true);
            XSLFTextRun r = p.addNewTextRun();
            String text = bullets.get(i);
            r.setText(text.length() > 60 ? text.substring(0, 60) + "…" : text);
            r.setFontSize(18.0);
        }
    }
}
