package top.dddpeter.himate.service;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import top.dddpeter.himate.model.SseEvent;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 会话流广播器：同一会话的流式事件分发给所有接入的窗口（主窗口 + 观看窗口）。
 *
 * <p>多开窗口同会话时，后开的窗口不报错而是接入实时流；接入时先重放已生成的文本，
 * 保证画面连续。发送失败的订阅者（窗口关闭/断开）自动移除，不影响其余订阅者。
 *
 * <p>观看端通过 {@code userMessageId}/{@code assistantId} 复用发起端的消息 id，
 * 多窗口消息合并时天然去重。
 */
class StreamHub {

    private final List<SseEmitter> subscribers = new CopyOnWriteArrayList<>();
    /** 已广播的正文积累（供后接入窗口重放）。读写都要进 bufferLock：join 在 HTTP 线程、广播在流线程。 */
    private final StringBuilder replayBuffer = new StringBuilder();
    /** 保护 replayBuffer 的锁（StringBuilder 非线程安全）。 */
    private final Object bufferLock = new Object();
    /** 流开始时间（活跃流列表展示用）。 */
    private final long startedAt = System.currentTimeMillis();
    /** 触发本流的消息（前端自动接入时用于合成用户气泡）。 */
    private final String userMessage;
    /** 发起端的消息 id（观看端复用，保证合并去重）。 */
    private final String userMessageId;
    private final String assistantId;

    StreamHub(SseEmitter mainEmitter, String userMessage, String userMessageId, String assistantId) {
        this.userMessage = userMessage == null ? "" : userMessage;
        this.userMessageId = userMessageId == null || userMessageId.isBlank() ? "watch-u-" + startedAt : userMessageId;
        this.assistantId = assistantId == null || assistantId.isBlank() ? "watch-a-" + startedAt : assistantId;
        subscribers.add(mainEmitter);
    }

    long startedAt() {
        return startedAt;
    }

    String userMessage() {
        return userMessage;
    }

    /** 观看窗口接入：先推 watching 通知（携带消息 id）与已积累文本，再订阅后续事件。 */
    void join(SseEmitter emitter) {
        String replay;
        synchronized (bufferLock) {
            replay = replayBuffer.toString();
        }
        try {
            emitter.send(SseEvent.watching(userMessageId, assistantId, userMessage));
            if (!replay.isEmpty()) {
                emitter.send(SseEvent.text(replay));
            }
        } catch (Exception ignored) {
            return;
        }
        subscribers.add(emitter);
    }

    /** 广播一个正文 token（并记入重放缓冲）。 */
    void broadcastText(String token) {
        synchronized (bufferLock) {
            replayBuffer.append(token);
        }
        send(SseEvent.text(token));
    }

    /**
     * 确保已广播文本以空行结尾（工具轮次之间的段落分隔）。
     *
     * <p>多轮工具调用时，每轮 LLM 输出的旁白末尾通常不带换行（因为紧跟 tool call），
     * 框架把各轮文本直接拼接后会出现「上一轮收尾：下一轮开头」糊成一句。
     * 在工具执行边界补一次分隔，已有空行时不重复补。
     *
     * <p>补的分隔经 {@link #broadcastText(String)} 同时写入重放缓冲并推给在线订阅者，
     * 因此后接入窗口的重放内容与实时流一致（不会出现 1 字节偏差）。
     */
    void ensureParagraphBreak() {
        String separator;
        synchronized (bufferLock) {
            int len = replayBuffer.length();
            if (len == 0) {
                return;
            }
            if (replayBuffer.charAt(len - 1) == '\n') {
                // 已以换行结尾：单换行补成空行，空行则不动
                if (len >= 2 && replayBuffer.charAt(len - 2) == '\n') {
                    return;
                }
                separator = "\n";
            } else {
                separator = "\n\n";
            }
            replayBuffer.append(separator);
        }
        // 锁外发送：避免订阅者 send 阻塞时把 buffer 锁一起拖住
        send(SseEvent.text(separator));
    }

    /** 广播任意事件；发送失败的订阅者移除。 */
    void send(SseEmitter.SseEventBuilder event) {
        for (SseEmitter subscriber : subscribers) {
            try {
                subscriber.send(event);
            } catch (Exception e) {
                subscribers.remove(subscriber);
            }
        }
    }

    /** 流结束：完成所有订阅者。 */
    void completeAll() {
        for (SseEmitter subscriber : subscribers) {
            try {
                subscriber.complete();
            } catch (Exception ignored) {}
        }
        subscribers.clear();
    }
}
