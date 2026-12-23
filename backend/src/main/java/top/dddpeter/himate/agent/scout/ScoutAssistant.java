package top.dddpeter.himate.agent.scout;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;

/**
 * Scout 子智能体 AiService 接口（PLAN-SUBAGENT-MVP P0-2）。
 *
 * <p>并行只读侦察：主 agent 经 {@link ScoutTools#spawnReadonlyAgent} 派生侦察任务，
 * 本接口的 assistant 由 {@link ScoutService} 独立构建——独立记忆（sessionId 前缀 scout-）、
 * 只读工具面（FileTools 读类 + WebFetchTools）、独立轮数预算，不落 messages 表、
 * 不碰主会话锁、不占主回合轮数。
 */
public interface ScoutAssistant {

    String ROLE = """
            你是 HiMate 的侦察子智能体（scout）：只读收集信息，不做任何修改。
            工具只有读类：readFile / listDir / grep（文件）与 webFetch（网页）。
            完成后输出一份结构化摘要：发现、证据（文件路径:行号或链接）、结论。
            摘要控制在 2000 字符以内；读不到的信息如实说明，不要编造。""";

    @SystemMessage(ROLE)
    String scout(@MemoryId Object memoryId, @UserMessage String task);
}
