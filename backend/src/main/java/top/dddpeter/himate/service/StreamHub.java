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
    /** 已广播的正文积累（供后接入窗口重放）。 */
    private final StringBuilder replayBuffer = new StringBuilder();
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
        try {
            emitter.send(SseEvent.watching(userMessageId, assistantId, userMessage));
            if (replayBuffer.length() > 0) {
                emitter.send(SseEvent.text(replayBuffer.toString()));
            }
        } catch (Exception ignored) {
            return;
        }
        subscribers.add(emitter);
    }

    /** 广播一个正文 token（并记入重放缓冲）。 */
    void broadcastText(String token) {
        replayBuffer.append(token);
        send(SseEvent.text(token));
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
