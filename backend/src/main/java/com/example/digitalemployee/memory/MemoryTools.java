package com.example.digitalemployee.memory;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 暴露给 LLM 的共享记忆工具（OpenViking）。
 *
 * <p>使用时机由 @Tool 描述约束：需要历史上下文时召回；用户明确要求记住时保存。
 * 失败绝不抛异常，返回可读的降级提示，避免污染工具链。
 */
@Component
@ConditionalOnProperty(name = "openviking.enabled", havingValue = "true")
public class MemoryTools {

    private static final Logger log = LoggerFactory.getLogger(MemoryTools.class);

    private final OpenVikingClient client;

    public MemoryTools(OpenVikingClient client) {
        this.client = client;
    }

    @Tool("从团队共享记忆中检索与问题相关的历史知识、事实、决策或偏好。"
            + "当用户问题涉及过往记录、团队偏好、部署环境、历史决策，或你不确定且记忆可能有帮助时调用。"
            + "返回相关记忆摘要列表（含匹配度）。")
    public String recallSharedMemory(@P("检索关键词或完整问题") String query) {
        log.info("recallSharedMemory: {}", query);
        List<OpenVikingClient.MemoryHit> hits = client.search(query);
        if (hits.isEmpty()) {
            return "共享记忆中没有找到相关内容。";
        }
        StringBuilder sb = new StringBuilder("共享记忆命中 %d 条：".formatted(hits.size()));
        for (int i = 0; i < hits.size(); i++) {
            OpenVikingClient.MemoryHit h = hits.get(i);
            sb.append("\n%d. [匹配度%.2f] %s".formatted(i + 1, h.score(), h.abstractText()));
        }
        return sb.toString();
    }

    @Tool("将重要信息保存到团队共享记忆，供以后召回。"
            + "仅在用户明确要求「记住/保存这个」或信息具备长期价值（如部署环境、团队约定、项目决策）时调用。"
            + "content 必须是完整自包含的陈述句。")
    public String saveSharedMemory(@P("要记住的信息，完整自包含的句子") String content) {
        log.info("saveSharedMemory: {}", content);
        boolean ok = client.save("assistant", content);
        return ok ? "已保存到共享记忆。" : "记忆服务暂不可用，保存失败，请稍后再试。";
    }
}
