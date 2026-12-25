package top.dddpeter.himate.agent.scout;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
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
                    name = "profileId", required = false) String profileId,
            @ToolMemoryId Object memoryId) {
        log.info("spawnReadonlyAgent: task={}", task == null ? "" : task.substring(0, Math.min(120, task.length())));
        // memoryId = 主会话 id：子代理过程事件（turns/工具调用）转发到主会话的 SSE 流，
        // 前端据此渲染独立折叠组（PLAN-SUBAGENT-VISUAL）。拿不到就不转发（只落库审计）。
        String sessionId = memoryId == null ? null : memoryId.toString();
        return format(scoutService.spawn(task, profileId, sessionId));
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

    /**
     * 可写档结果渲染（静态，供 Task 兼容工具复用）。
     *
     * <p>与只读档分开口径：可写档的产物是「改了什么 + 验证结果」，
     * 措辞上要明确告诉主 agent 事情已经落地了（可写档真的改了文件）。
     */
    public static String formatWorker(ScoutService.ScoutRun run) {
        if ("done".equals(run.status())) {
            return "执行子代理完成（" + run.scoutId() + "，耗时 " + (run.durationMs() / 1000) + "s）：\n"
                    + run.summary()
                    + (run.artifactPath() == null ? "" : "\n（完整报告：" + run.artifactPath() + "）");
        }
        if ("loop_aborted".equals(run.status())) {
            // 熔断终止：明确告诉主模型「换问法/拆任务」，而不是让它原样再派一次（会再撞同一堵墙）
            return "执行子代理因工具重复调用死循环被熔断终止（" + run.scoutId() + "）："
                    + (run.error() == null ? "无附加信息" : run.error())
                    + "\n该任务在子代理内陷入了重复调用循环，原样再派发大概率复发；"
                    + "请拆小任务、换更具体的指令，或改由主会话直接处理。";
        }
        return "执行子代理未完成（status=" + run.status() + "）："
                + (run.error() == null ? "无附加信息" : run.error());
    }
    /**
     * 派生一路可写执行子智能体（PLAN-WRITABLE-SUBAGENT）。
     *
     * <p>与 {@link #spawnReadonlyAgent} 平级：只读档收集信息，可写档改文件、跑命令并自验。
     * 写操作走主会话既有的确认与模式门（子代理不绕过审批）。
     */
    @Tool("派生一个可写执行子智能体完成独立的多步实现任务（改文件、跑命令、自验），"
            + "返回执行报告（做了什么 + 验证结果）。适合把「改一批文件并跑测试」这类"
            + "会塞满主上下文的活儿从主对话剥离。子智能体有写权限，会弹确认卡等用户拍板；"
            + "在只读模式（ask/plan）下会被拒绝。")
    public String spawnWritableAgent(
            @P(value = "执行任务描述：要改什么、去哪改、怎么验证", name = "task", required = true) String task,
            @P(value = "子代理用的模型档案 id，留空跟随默认档案",
                    name = "profileId", required = false) String profileId,
            @ToolMemoryId Object memoryId) {
        log.info("spawnWritableAgent: task={}", task == null ? "" : task.substring(0, Math.min(120, task.length())));
        String sessionId = memoryId == null ? null : memoryId.toString();
        return formatWorker(scoutService.spawnWritable(task, profileId, sessionId));
    }
}
