package top.dddpeter.himate.agent.scout;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Scout 委派工具（PLAN-SUBAGENT-MVP P0-2）：主 agent 经此派生只读侦察子智能体。
 *
 * <p>注册进 CHAT 家族（{@code AssistantRegistry.builtinToolsFor}）；子 agent 不落
 * messages 表、不碰会话锁、不占主回合轮数——见 {@link ScoutService} 类注释。
 */
@Component
public class ScoutTools {

    private static final Logger log = LoggerFactory.getLogger(ScoutTools.class);

    private final ScoutService scoutService;

    public ScoutTools(ScoutService scoutService) {
        this.scoutService = scoutService;
    }

    /**
     * 派生一路只读侦察。阻塞直到侦察完成（成功/失败/超时），返回 ≤2000 字符摘要。
     * 需要多路并行侦察时连续调用本工具即可（并发上限见服务端配置）。
     */
    @Tool("派生一个只读侦察子智能体执行独立的信息收集任务（查代码、读文档、搜网页），"
            + "返回 ≤2000 字符的结构化摘要。适合把「大量阅读检索」从主对话剥离："
            + "如多方案对比、大范围代码勘察、多链接调研。子智能体只有读类工具"
            + "（readFile/listDir/grep/webFetch），不能改文件或执行命令；"
            + "多次调用可并行侦察不同主题。task 中的文件/目录路径一律写绝对路径"
            + "（子智能体没有项目工作目录，相对路径会解析到错误位置）。")
    public String spawnReadonlyAgent(
            @P(value = "侦察任务描述：要查什么、在哪查、期望得到什么结论", name = "task", required = true) String task,
            @P(value = "侦察用的模型档案 id，留空跟随默认档案（可用便宜模型做侦察）",
                    name = "profileId", required = false) String profileId) {
        log.info("spawnReadonlyAgent: task={}", task == null ? "" : task.substring(0, Math.min(120, task.length())));
        return format(scoutService.spawn(task, profileId));
    }

    /**
     * 侦察结果渲染（静态，供 Task 兼容工具复用——Task 走子代理语义时与本工具同一副面孔）。
     */
    public static String format(ScoutService.ScoutRun run) {
        if ("done".equals(run.status())) {
            return "侦察完成（" + run.scoutId() + "，耗时 " + (run.durationMs() / 1000) + "s）：\n" + run.summary()
                    + (run.artifactPath() == null ? "" : "\n（原文：" + run.artifactPath() + "）");
        }
        return "侦察未完成（status=" + run.status() + "）："
                + (run.error() == null ? "无附加信息" : run.error());
    }
}
