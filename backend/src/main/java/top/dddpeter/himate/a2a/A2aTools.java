package top.dddpeter.himate.a2a;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.springframework.stereotype.Component;

/**
 * A2A 出站工具门面（PLAN-A2A-V1 #15）：让模型能发现/调用其他 A2A agent。
 *
 * <p>条件注册：只有存在启用的出站对端时才挂进 assistant（{@code AssistantRegistry.builtinToolsFor}），
 * 避免每次会话白付工具 spec 的 token。
 *
 * <p>{@code @Tool} 方法名即运行时工具名（AGENTS.md 红线），参数名用 {@code @P(name=…)} 显式声明。
 */
@Component
public class A2aTools {

    private final A2aClient client;

    public A2aTools(A2aClient client) {
        this.client = client;
    }

    @Tool("拉取远端 A2A agent 的 Agent Card（名称、能力、技能、协议版本），用于在调用前了解对方能做什么。"
            + "url 是对端基址，如 http://localhost:9999。")
    public String a2aDiscover(@P(value = "远端 A2A agent 的基址", name = "url", required = true) String url) {
        return client.discover(url);
    }

    @Tool("向远端 A2A agent 发送自然语言任务并返回其回复。agent 是已配置的对端名（不是子 agent，是独立的另一个 agent）。"
            + "带上一次回复里的 context_id 可继续多轮对话。")
    public String a2aCall(
            @P(value = "已配置的对端名", name = "agent", required = true) String agent,
            @P(value = "要发送的任务/消息", name = "message", required = true) String message,
            @P(value = "上一次回复的 context_id（多轮续聊时传）", name = "context_id", required = false) String contextId) {
        return client.call(agent, message, contextId);
    }

    @Tool("列出已配置的 A2A 出站对端（名称、地址、启用状态）。")
    public String a2aListPeers() {
        return client.listPeers();
    }
}
