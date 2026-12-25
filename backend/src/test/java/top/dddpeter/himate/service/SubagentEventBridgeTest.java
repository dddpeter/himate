package top.dddpeter.himate.service;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 子代理过程事件桥单测（PLAN-SUBAGENT-VISUAL）。
 *
 * <p>桥是「子代理过程可见」的唯一通路，坏了就是静默失效——用户看不到任何异常，
 * 只看到子代理黑盒跑了半天。故此处钉住四件事：
 * <ol>
 *   <li><b>事件载荷</b>：字段名齐、且不与主链路的 round/kind 混用；</li>
 *   <li><b>工具调用事件</b>：执行前后各一条，同一 toolId，结束事件带输出；</li>
 *   <li><b>失败不吞</b>：被包装的工具抛错时原样抛出（不能因观测而改变执行语义）；</li>
 *   <li><b>无活动流不炸</b>：可视化绝不拖累子代理执行。</li>
 * </ol>
 */
class SubagentEventBridgeTest {

    /** 事件载荷含子代理标识与轮次。 */
    @Test
    void 事件载荷含子代理标识与轮次() {
        Map<String, Object> data = top.dddpeter.himate.model.SseEvent.subagentPayload(
                "worker-abc", "worker", 3, "turn", Map.of("text", "本轮输出"));

        assertAll(
                () -> assertEquals("worker-abc", data.get("workerId")),
                () -> assertEquals("worker", data.get("tier")),
                () -> assertEquals(3, data.get("subRound")),
                () -> assertEquals("turn", data.get("subKind")),
                () -> assertEquals("本轮输出", data.get("text")));
    }

    /** 轮次字段名是 subRound 而非 round：round 在本项目已是主链路 agent 轮次字段。 */
    @Test
    void 轮次字段不与主链路round混用() {
        Map<String, Object> data = top.dddpeter.himate.model.SseEvent.subagentPayload(
                "worker-abc", "worker", 7, "turn", Map.of());

        assertAll(
                () -> assertEquals(7, data.get("subRound")),
                () -> assertFalse(data.containsKey("round"), "不得占用主链路的 round 字段名"),
                () -> assertFalse(data.containsKey("kind"), "不得占用 confirm 载荷的 kind 字段名"));
    }

    /** 工具执行前后各发一条事件，同一 toolId，结束事件带输出。 */
    @Test
    void 工具调用前后各发一条事件() {
        List<Map<String, Object>> events = new ArrayList<>();
        var bridge = new SubagentEventBridge(new CapturingHub(), "worker-abc", "worker", events::add);
        var recorder = new RecordingToolExecutor("ok");
        var request = ToolExecutionRequest.builder()
                .name("writeFile")
                .arguments("{\"path\":\"a.txt\"}")
                .build();

        ToolExecutionResult result = bridge.forward(recorder).executeWithContext(request, null);

        assertAll(
                () -> assertEquals("ok", result.resultText()),
                () -> assertEquals(2, events.size(), "应有开始与结束两条事件"),
                () -> assertEquals("writeFile", events.get(0).get("toolName")),
                () -> assertTrue(String.valueOf(events.get(0).get("input")).contains("a.txt")),
                () -> assertEquals(Boolean.TRUE, events.get(1).get("done")),
                () -> assertEquals("ok", events.get(1).get("output")),
                () -> assertEquals(events.get(0).get("toolId"), events.get(1).get("toolId"),
                        "开始与结束事件须同 toolId（前端据此配对）"));
    }

    /** 工具失败：事件照样发出（结束事件带失败信息），异常原样抛出。 */
    @Test
    void 工具失败时异常原样抛出且有失败事件() {
        List<Map<String, Object>> events = new ArrayList<>();
        var bridge = new SubagentEventBridge(new CapturingHub(), "worker-abc", "worker", events::add);
        var recorder = new RecordingToolExecutor("boom");
        var request = ToolExecutionRequest.builder().name("writeFile").arguments("{}").build();

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> bridge.forward(recorder).executeWithContext(request, null));

        assertAll(
                () -> assertEquals("boom", thrown.getMessage()),
                () -> assertEquals(2, events.size()),
                () -> assertTrue(String.valueOf(events.get(1).get("output")).contains("失败")));
    }

    /** 终态事件携带状态（前端折叠组据此从「运行中」切到终态）。 */
    @Test
    void 终态事件携带状态() {
        List<Map<String, Object>> events = new ArrayList<>();
        var bridge = new SubagentEventBridge(new CapturingHub(), "worker-abc", "worker", events::add);
        bridge.finalEvent("timeout");
        assertAll(
                () -> assertEquals(1, events.size()),
                () -> assertEquals("final", events.get(0).get("subKind")),
                () -> assertEquals("timeout", events.get(0).get("status")));
    }

    /** 无 hub（无活动流）时桥不抛——可视化绝不能影响子代理执行。 */
    @Test
    void 无活动流时不抛() {
        var bridge = new SubagentEventBridge(null, "worker-abc", "worker");
        bridge.finalEvent("done");
        assertEquals(0, bridge.currentRound(), "无 hub 时轮次计数不推进");
    }

    // ==================== 辅助 ====================

    /** 假执行器：直接返回结果或抛错。 */
    private static final class RecordingToolExecutor implements ToolExecutor {
        private final String result;

        RecordingToolExecutor(String result) {
            this.result = result;
        }

        @Override
        public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
            if ("boom".equals(result)) {
                throw new IllegalStateException("boom");
            }
            return ToolExecutionResult.builder().resultText(result).build();
        }

        @Override
        public String execute(ToolExecutionRequest request, Object memoryId) {
            return result;
        }
    }

    /** 假 hub：只收不发。 */
    private static final class CapturingHub extends StreamHub {
        private int count;

        CapturingHub() {
            super(new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(), "", "", "", "");
        }

        @Override
        void sendProcess(String snapshotKey,
                         org.springframework.web.servlet.mvc.method.annotation.SseEmitter.SseEventBuilder event) {
            count++;
        }
    }
}
