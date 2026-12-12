package top.dddpeter.himate.memory;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 超大纯文本工具结果占位（evictOversizedToolResults，2026-12-12 700K 400 死循环根治）：
 * 多轮累积的巨型 tool result（如递归自嵌套的 recallHistory 输出）钉在保留区跨轮原样重放，
 * 切到大窗口模型后整窗口撞 provider 报 400。恢复（bind）与 provider 400（markContextOverflow）
 * 都会调 {@link AutoCompactingChatMemory#evictOversizedToolResults()} 把单条超预算的 tool result
 * 整条 tombstone 占位 + 归档，下一轮重发不再原样重放。
 */
class AutoCompactingChatMemoryOversizedEvictionTest {

    /** 单条 20 万字符（> 100K 硬阈值），模拟多轮 recallHistory 递归累积出的巨型 tool result。 */
    private static final String BIG = "x".repeat(200_000);

    private static AutoCompactingChatMemory newMemory(List<ChatMessage> seed) {
        top.dddpeter.himate.model.ModelProfile profile = new top.dddpeter.himate.model.ModelProfile();
        UnaryOperator<AutoCompactingChatMemory.ModelProfileRef> supplier =
                ref -> new AutoCompactingChatMemory.ModelProfileRef(profile,
                        p -> { throw new IllegalStateException("本测试不应触发摘要"); },
                        p -> { throw new IllegalStateException("本测试不应触发摘要"); });
        AutoCompactingChatMemory m =
                new AutoCompactingChatMemory("ovs-test", supplier, 200_000, null, e -> { });
        m.bindStore(new AutoCompactingChatMemoryTest.InMemoryStore(seed));
        return m;
    }

    private static List<ChatMessage> seedWithOneBigOneSmall() {
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        seed.add(UserMessage.from("任务"));
        seed.add(AiMessage.from(List.of(ToolExecutionRequest.builder()
                .id("t1").name("recallHistory").arguments("{}").build())));
        seed.add(ToolExecutionResultMessage.from("t1", "recallHistory", BIG));
        seed.add(UserMessage.from("继续"));
        seed.add(AiMessage.from(List.of(ToolExecutionRequest.builder()
                .id("t2").name("loadImage").arguments("{}").build())));
        seed.add(ToolExecutionResultMessage.from("t2", "loadImage", "小结果"));
        return seed;
    }

    @Test
    void bindEvictsOversizedToolResultButKeepsSmall() {
        AutoCompactingChatMemory m = newMemory(seedWithOneBigOneSmall());

        ToolExecutionResultMessage big = (ToolExecutionResultMessage) m.messages().get(3);
        ToolExecutionResultMessage small = (ToolExecutionResultMessage) m.messages().get(6);

        // 20 万字符的巨型结果被整条 tombstone 占位（正文换成长度极短的提示）
        assertTrue(big.text().length() < 500, "巨型 tool result 应被占位为短 tombstone，实际长度 " + big.text().length());
        assertTrue(!BIG.startsWith(big.text()), "占位后不得保留 20 万字符原文");
        // 小结果原样保留（占位只打超标的那一条）
        assertEquals("小结果", small.text(), "未超标的小 tool result 不得被占位");
    }

    @Test
    void evictOversizedToolResultsIsIdempotent() {
        AutoCompactingChatMemory m = newMemory(seedWithOneBigOneSmall());
        // bindStore 已跑过一次 capOversizedResultOnBind（占位巨型结果）
        int second = m.evictOversizedToolResults();
        assertEquals(0, second, "占位后已无超标 tool result，再次调用应返回 0（幂等）");
        int third = m.evictOversizedToolResults();
        assertEquals(0, third, "第三次调用同样返回 0（幂等）");
    }

    @Test
    void evictOversizedToolResultsNoopWhenNoneOversized() {
        List<ChatMessage> seed = new ArrayList<>();
        seed.add(SystemMessage.from("sys"));
        seed.add(UserMessage.from("纯文本问题"));
        seed.add(AiMessage.from("纯文本回答"));
        AutoCompactingChatMemory m = newMemory(seed);

        int evicted = m.evictOversizedToolResults();
        assertEquals(0, evicted, "无 tool result 应返回 0");
        assertEquals(3, m.messages().size(), "无超标结果时窗口内容不变");
    }

    /**
     * markContextOverflow 兜底调用路径验证：provider 报 400 时 markContextOverflow 除回收图片外
     * 也调 evictOversizedToolResults（本测试的巨型结果已在 bind 阶段被占位，此处仅验证
     * markContextOverflow 走这条路径不损坏窗口、保持幂等、且超大原文确实已不在窗口里）。
     *
     * <p>取舍说明：markContextOverflow「比 bind 多占位一条」的差异行为（结果在大窗口下生成、
     * 切到小窗口模型后才超标）依赖两次 refreshWindowCache 之间窗口变化，而该缓存有 5s TTL、
     * 单测内无法跨 TTL 变窗口，故不单独断言该差异——差异逻辑已收敛到被测的
     * {@link AutoCompactingChatMemory#evictOversizedToolResults()}，由用例 1/2/3 覆盖。
     */
    @Test
    void markContextOverflowIsSafeAndKeepsWindowValid() {
        AutoCompactingChatMemory m = newMemory(seedWithOneBigOneSmall());

        m.markContextOverflow();

        ToolExecutionResultMessage big = (ToolExecutionResultMessage) m.messages().get(3);
        ToolExecutionResultMessage small = (ToolExecutionResultMessage) m.messages().get(6);
        assertTrue(big.text().length() < 500, "markContextOverflow 后超标结果仍为短 tombstone");
        assertEquals("小结果", small.text(), "小结果不受 markContextOverflow 影响");
        assertEquals(7, m.messages().size(), "markContextOverflow 只改正文，不增删消息槽");
        // 再调一次：已占位的跳过（幂等），markContextOverflow 本身不重复占位
        int again = m.evictOversizedToolResults();
        assertEquals(0, again, "已占位后再次 evictOversizedToolResults 应返回 0（幂等）");
    }
}
