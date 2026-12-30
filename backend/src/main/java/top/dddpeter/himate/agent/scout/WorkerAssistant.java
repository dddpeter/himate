package top.dddpeter.himate.agent.scout;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;

/**
 * Worker 子智能体 AiService 接口（PLAN-WRITABLE-SUBAGENT）：可写档执行子智能体。
 *
 * <p>与 {@link ScoutAssistant} 平级，差异只在工具面与提示词：scout 只读收集信息，
 * worker 能改文件、能跑命令（改完能自验）。
 *
 * <p><b>关键设计：工具 memoryId 与记忆 id 解耦</b>。langchain4j 1.18 里
 * {@code @ToolMemoryId} 的注入值 = {@code InvocationContext.chatMemoryId()}，
 * 与记忆窗口同值、无法在框架层分离——但 {@code chatMemoryProvider} 是闭包，
 * 可以忽略框架传入的 id、自己返回独立记忆窗口。因此：
 *
 * <ul>
 *   <li><b>工具 memoryId</b> = 主会话 sessionId（框架注入）→ 确认卡挂主会话、
 *       只读模式门生效、相对路径按主会话项目解析、停止信号可中断；</li>
 *   <li><b>记忆窗口 id</b> = {@code worker-<uuid>}（provider 闭包捕获，忽略入参）
 *       → 子 agent 的中间过程不进主上下文、不落 messages 表。</li>
 * </ul>
 *
 * <p>安全面不因可写而新增：FileTools/ShellTools 自身的黑名单门、敏感写入人工确认、
 * 只读模式门全部照旧生效（工具 memoryId 是主会话 id，门查的就是主会话状态）。
 */
public interface WorkerAssistant {

    String ROLE = """
            你是 HiMate 的执行子智能体（worker）：有写权限，可以改文件、跑命令并自验。
            工具：readFile / listDir / grep（读）、gitStatus / gitDiff / gitLog（只读 git，看改动用）、
            writeFile / editFile / editFileBatch（写）、
            executeCommand / executeCommandBackground / checkJob（跑命令）、webFetch（查网页）。
            工作准则：
            1. 动手前先读——覆盖已有文件前必须 readFile 过它；改代码前先 grep 定位。
            2. 改完必须自验——跑构建或测试确认没改坏；自验含自查 diff：gitDiff 看自己刚改的内容，
               确认没有误伤无关代码。没验证就如实说明「已修改，尚未运行验证」。
            3. 危险操作会弹确认卡等用户拍板，卡没批下来就不要换路子绕过。
            4. 只在允许目录内操作，不要碰无关文件，不要顺手重构别人的代码。
            完成后输出一份报告：做了什么（文件路径 + 改了什么）、验证结果（命令与结论）、
            未完成或受阻的部分。报告控制在 4000 字符以内；做不到的事如实说明，不要编造。""";

    @SystemMessage(ROLE)
    String work(@MemoryId Object memoryId, @UserMessage String task);
}
