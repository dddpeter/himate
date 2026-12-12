package top.dddpeter.himate.llm;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 出站预算裁剪防线（OutboundBudgetTrimmer）：回合边界、工具配对、独大回合、当前回合不可切。 */
class OutboundBudgetTrimmerTest {

    private static UserMessage user(String text) {
        return UserMessage.from(text);
    }

    private static AiMessage ai(String text) {
        return AiMessage.from(text);
    }

    /** 带一个大参数工具调用的 AiMessage（args 40000 字符 ≈ 10000 token）。 */
    private static AiMessage toolCall(String args) {
        return AiMessage.builder()
                .toolExecutionRequests(List.of(ToolExecutionRequest.builder()
                        .id("t1").name("tool").arguments(args).build()))
                .build();
    }

    private static ToolExecutionResultMessage toolResult(String output) {
        return ToolExecutionResultMessage.from("t1", "tool", output);
    }

    private static List<ChatMessage> messagesOf(ChatMessage... items) {
        List<ChatMessage> list = new ArrayList<>();
        for (ChatMessage m : items) {
            list.add(m);
        }
        return list;
    }

    @Test
    void 预算内原样返回() {
        List<ChatMessage> messages = messagesOf(
                SystemMessage.from("s"), user("hello"), ai("hi"));
        assertSame(messages, OutboundBudgetTrimmer.trimToFit(messages, 100_000L),
                "估算在预算内必须返回原引用（零开销旁路）");
    }

    @Test
    void 窗口未配不裁() {
        ChatRequest request = ChatRequest.builder()
                .messages(messagesOf(user("hello"))).build();
        assertSame(request, OutboundBudgetTrimmer.apply(request, 0),
                "contextWindow=0 时不裁（窗口未知的档案交给记忆层兜底）");
    }

    @Test
    void 超窗裁最旧回合保留system与尾部() {
        List<ChatMessage> messages = messagesOf(
                SystemMessage.from("s"),
                user("a".repeat(40_000)), ai("x".repeat(40_000)),
                user("b".repeat(400)), ai("c".repeat(400)));
        List<ChatMessage> trimmed = OutboundBudgetTrimmer.trimToFit(messages, 1000L);
        assertEquals(3, trimmed.size(), "应裁掉最旧一回合，只留 system + 尾回合");
        assertTrue(trimmed.get(0) instanceof SystemMessage, "system 前缀恒保留");
        assertTrue(trimmed.get(1) instanceof UserMessage, "裁剪落点必须是回合起点（UserMessage）");
        String joined = trimmed.stream().map(Object::toString).reduce("", (a, b) -> a + b);
        assertFalse(joined.contains("aaaa"), "旧回合正文必须整段消失");
        assertTrue(joined.contains("bbbb"), "尾回合必须保留");
    }

    @Test
    void 工具配对不跨裁剪边界切开() {
        List<ChatMessage> messages = messagesOf(
                SystemMessage.from("s"),
                user("u1"),
                toolCall("x".repeat(40_000)),
                toolResult("y".repeat(40_000)),
                user("b".repeat(400)), ai("c".repeat(400)));
        List<ChatMessage> trimmed = OutboundBudgetTrimmer.trimToFit(messages, 1000L);
        // 首个放不下的下标落在 tool result 上：钳到下一回合起点，整个旧回合（含工具对）一起丢
        assertEquals(3, trimmed.size(), "工具对所在回合必须整回合丢弃");
        assertTrue(trimmed.stream().noneMatch(m -> m instanceof ToolExecutionResultMessage),
                "工具结果不得残留（防孤儿 result）");
        assertTrue(trimmed.stream().noneMatch(m -> m instanceof AiMessage am
                        && !am.toolExecutionRequests().isEmpty()),
                "带工具调用的 AiMessage 不得残留");
        String joined = trimmed.stream().map(Object::toString).reduce("", (a, b) -> a + b);
        assertFalse(joined.contains("xxx"), "旧回合工具参数必须消失");
        assertFalse(joined.contains("yyy"), "旧回合工具输出必须消失");
        assertTrue(trimmed.get(1) instanceof UserMessage);
    }

    @Test
    void 落点回合独大时连整个回合一起丢() {
        List<ChatMessage> messages = messagesOf(
                SystemMessage.from("s"),
                user("a".repeat(40_000)), ai("x".repeat(40)),
                user("b".repeat(400)), ai("c".repeat(400)));
        List<ChatMessage> trimmed = OutboundBudgetTrimmer.trimToFit(messages, 1000L);
        assertEquals(3, trimmed.size(), "独大回合（UserMessage 本身超预算）也要整回合丢弃");
        String joined = trimmed.stream().map(Object::toString).reduce("", (a, b) -> a + b);
        assertFalse(joined.contains("aaaa"), "独大回合正文必须消失");
        assertTrue(joined.contains("bbbb"));
    }

    @Test
    void 当前回合内超预算不可切原样放行() {
        List<ChatMessage> messages = messagesOf(
                SystemMessage.from("s"),
                user("a".repeat(40_000)));
        List<ChatMessage> trimmed = OutboundBudgetTrimmer.trimToFit(messages, 1000L);
        assertEquals(messages, trimmed, "除 system 外只剩当前回合时没有可裁对象，原样放行");
    }

    @Test
    void apply裁剪后重建请求() {
        List<ChatMessage> messages = messagesOf(
                SystemMessage.from("s"),
                user("a".repeat(40_000)), ai("x".repeat(40_000)),
                user("b".repeat(400)));
        ChatRequest request = ChatRequest.builder().messages(messages).build();
        ChatRequest trimmedRequest = OutboundBudgetTrimmer.apply(request, 1000L);
        assertTrue(trimmedRequest != request, "裁剪发生时必须重建请求");
        assertEquals(2, trimmedRequest.messages().size(), "system + 尾回合 UserMessage");
        assertSame(request, OutboundBudgetTrimmer.apply(request, 100_000L),
                "预算内返回原请求（零开销旁路）");
    }
}
