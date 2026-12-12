package top.dddpeter.himate.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import top.dddpeter.himate.model.SseEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 会话流广播器：同一会话的流式事件分发给所有接入的窗口（主窗口 + 观看窗口）。
 *
 * <p>多开窗口同会话时，后开的窗口不报错而是接入实时流；接入时先重放已生成的文本，
 * 保证画面连续。发送失败的订阅者（窗口关闭/断开）自动移除，不影响其余订阅者。
 *
 * <p>观看端通过 {@code userMessageId}/{@code assistantId} 复用发起端的消息 id，
 * 多窗口消息合并时天然去重。
 *
 * <p><b>join 的有序接入</b>：重放与订阅之间存在竞态——先订阅再重放，重放间隙广播的
 * token 会重复；先重放再订阅，间隙的 token 会丢失。现在 join 时（持 bufferLock）把
 * 订阅者同时记入「缓冲名单」，此后广播的 token 不直发而是排进该订阅者的待发队列；
 * 重放完毕后在同一把锁内摘缓冲并按序补发队列——广播线程要么在补发前排进队列、
 * 要么在补发后直发，不存在穿插。
 */
class StreamHub {

    private static final Logger log = LoggerFactory.getLogger(StreamHub.class);

    private final List<SseEmitter> subscribers = new CopyOnWriteArrayList<>();
    /** 已广播的正文积累（供后接入窗口重放）。读写都要进 bufferLock：join 在 HTTP 线程、广播在流线程。 */
    private final StringBuilder replayBuffer = new StringBuilder();
    /**
     * 过程事件快照缓冲（轮次/预算水位/工具轨迹，2026-12-10 观看端画面一致修复）：
     * join 前已发生的 round/progress/round_stat/tool_call/tool_result/thinking 不重放时，
     * 观看端的 turn-process 头部错显「已处理」而发起端在跑（owner 与观看端画面分叉）。
     * 只留「每个 id 最新一条」的压缩语义（round/progress 覆盖式，tool_call→tool_result 配对），
     * 防长回合把内存撑爆；buffered 队列在锁外逐条直发。
     */
    private final Map<String, SseEmitter.SseEventBuilder> processSnapshots = new java.util.LinkedHashMap<>();
    /** 保护 replayBuffer / processSnapshots 的锁（StringBuilder 非线程安全）。 */
    private final Object bufferLock = new Object();
    /** 正在重放中的订阅者：期间的事件不直发，排进 {@link #pending} 按序补发。 */
    private final Set<SseEmitter> buffered = ConcurrentHashMap.newKeySet();
    /**
     * 缓冲订阅者的待发队列：元素为 String（正文 token）或 {@link SseEmitter.SseEventBuilder}
     * （工具轨迹/轮次/确认卡等事件）。非文本事件也排队——观看端重放的几百毫秒里广播的
     * confirm_required 只推一次，直接跳过会让观看窗口整场看不到放行入口。
     */
    private final Map<SseEmitter, List<Object>> pending = new ConcurrentHashMap<>();
    /** 流是否已收尾（completeAll 之后 join 拒绝，防 join 死 hub 挂住观看窗口）。 */
    private volatile boolean closed;
    /** 用户已叫停（2026-12-06 16:14 事故：停止状态原先只记在前端 localStorage，没有该记录的
     *  客户端——另开浏览器标签/多窗口——3s 自动接入把 hub 仍在的余热流重新接回聊天窗）。
     *  后端为权威事实源：cancelStream 打标记，activeStreams 不再列出、join 一律拒绝。 */
    private volatile boolean userStopped;
    /** 流开始时间（活跃流列表展示用）。 */
    private final long startedAt = System.currentTimeMillis();
    /** 触发本流的消息（前端自动接入时用于合成用户气泡）。 */
    private final String userMessage;
    /** 发起端附件清单（name/path/kind）：watching 通知带给观看端重建附件气泡（可空）。 */
    private final List<Map<String, String>> userFiles;
    /** 发起端的消息 id（观看端复用，保证合并去重）。 */
    private final String userMessageId;
    private final String assistantId;
    /** 发起端 clientId（X-Client-Id 头，唯一 owner）；空=未声明（无头旧端，插话放行）。 */
    private final String ownerId;

    StreamHub(SseEmitter mainEmitter, String userMessage, String userMessageId, String assistantId, String ownerId) {
        this(mainEmitter, userMessage, userMessageId, assistantId, ownerId, null);
    }

    StreamHub(SseEmitter mainEmitter, String userMessage, String userMessageId, String assistantId, String ownerId,
            List<Map<String, String>> userFiles) {
        this.userMessage = userMessage == null ? "" : userMessage;
        this.userFiles = userFiles == null ? List.of() : List.copyOf(userFiles);
        this.userMessageId = userMessageId == null || userMessageId.isBlank() ? "watch-u-" + startedAt : userMessageId;
        this.assistantId = assistantId == null || assistantId.isBlank() ? "watch-a-" + startedAt : assistantId;
        this.ownerId = ownerId == null ? "" : ownerId.trim();
        subscribers.add(mainEmitter);
    }

    String ownerId() {
        return ownerId;
    }

    long startedAt() {
        return startedAt;
    }

    String userMessage() {
        return userMessage;
    }

    /** 用户叫停标记（后端权威）：活跃流列表据此过滤，观看接入据此拒绝。 */
    void markUserStopped() {
        this.userStopped = true;
    }

    boolean isUserStopped() {
        return userStopped;
    }

    /**
     * 观看窗口接入：先推 watching 通知（携带消息 id）与已积累文本，再订阅后续事件。
     *
     * @return false = hub 已收尾（closed），调用方应走 SESSION_BUSY 兜底而不是挂着观看
     */
    boolean join(SseEmitter emitter) {
        String replay;
        List<SseEmitter.SseEventBuilder> processReplay;
        synchronized (bufferLock) {
            if (closed) {
                return false;
            }
            // 订阅与缓冲登记一气呵成（持锁）：此刻起的事件只进队列，不会与重放穿插
            subscribers.add(emitter);
            buffered.add(emitter);
            pending.put(emitter, new ArrayList<>());
            replay = replayBuffer.toString();
            processReplay = new ArrayList<>(processSnapshots.values());
        }
        try {
            emitter.send(SseEvent.watching(userMessageId, assistantId, userMessage, userFiles));
            // 过程快照先于正文重放：前端按事件到达顺序消费，快照补齐 round/progress/工具
            // 轨迹后再拼正文，观看端的 turn-process 头部与发起端同源同构
            for (SseEmitter.SseEventBuilder event : processReplay) {
                emitter.send(event);
            }
            if (!replay.isEmpty()) {
                emitter.send(SseEvent.text(replay));
            }
        } catch (Exception e) {
            drop(emitter);
            return true;
        }
        // 重放完毕：持锁摘缓冲并按序补发——广播线程要么排进队列（补发前）、要么直发（补发后）
        synchronized (bufferLock) {
            List<Object> q = pending.remove(emitter);
            buffered.remove(emitter);
            if (q != null && !q.isEmpty()) {
                try {
                    for (Object item : q) {
                        emitter.send(item instanceof String s ? SseEvent.text(s) : (SseEmitter.SseEventBuilder) item);
                    }
                } catch (Exception e) {
                    subscribers.remove(emitter);
                }
            }
        }
        return true;
    }

    /** 广播一个正文 token（并记入重放缓冲）。已收尾的 hub 不再积累（幽灵流迟到回调的写入无意义）。 */
    void broadcastText(String token) {
        if (closed) {
            return;
        }
        long t0 = System.currentTimeMillis();
        List<SseEmitter> direct = enqueueToBuffered(token);
        for (SseEmitter subscriber : direct) {
            try {
                subscriber.send(SseEvent.text(token));
            } catch (Exception e) {
                subscribers.remove(subscriber);
            }
        }
        // 确认卡等阻塞性事件慢到用户能感知（2026-12-08：确认卡推送延迟实锤）——留痕便于定位
        long cost = System.currentTimeMillis() - t0;
        if (cost >= 200) {
            log.warn("SSE 广播耗时 {}ms: subscribers={} event={}", cost, subscribers.size(), token.length() + "字符");
        }
    }

    /**
     * 确保已广播文本以空行结尾（工具轮次之间的段落分隔）。
     *
     * <p>多轮工具调用时，每轮 LLM 输出的旁白末尾通常不带换行（因为紧跟 tool call），
     * 框架把各轮文本直接拼接后会出现「上一轮收尾：下一轮开头」糊成一句。
     * 在工具执行边界补一次分隔，已有空行时不重复补。
     *
     * <p>补的分隔经 {@link #broadcastText(String)} 同一路径写入重放缓冲与待发队列，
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
        for (SseEmitter subscriber : enqueueToBuffered(separator)) {
            try {
                subscriber.send(SseEvent.text(separator));
            } catch (Exception e) {
                subscribers.remove(subscriber);
            }
        }
    }

    /**
     * 把一段文本写入重放缓冲与缓冲订阅者的队列（持 bufferLock），返回需要直发的订阅者。
     * 广播线程在锁外直发，避免慢订阅者把 buffer 锁拖住。
     */
    private List<SseEmitter> enqueueToBuffered(String token) {
        List<SseEmitter> direct;
        synchronized (bufferLock) {
            replayBuffer.append(token);
            for (SseEmitter s : buffered) {
                List<Object> q = pending.get(s);
                if (q != null) {
                    q.add(token);
                }
            }
            direct = new ArrayList<>(subscribers);
            direct.removeAll(buffered);
        }
        return direct;
    }

    /**
     * 广播任意事件（工具轨迹/轮次/确认卡等非文本）；发送失败的订阅者移除。
     * 重放中的订阅者不跳过而是排队：与文本同序补发，重放窗口内广播的确认卡不丢失。
     */
    void send(SseEmitter.SseEventBuilder event) {
        List<SseEmitter> bufferedSubscribers = null;
        synchronized (bufferLock) {
            for (SseEmitter s : buffered) {
                List<Object> q = pending.get(s);
                if (q != null) {
                    q.add(event);
                }
            }
            if (!buffered.isEmpty()) {
                bufferedSubscribers = new ArrayList<>(buffered);
            }
        }
        long t0 = System.currentTimeMillis();
        for (SseEmitter subscriber : subscribers) {
            if (bufferedSubscribers != null && bufferedSubscribers.contains(subscriber)) {
                continue;
            }
            try {
                subscriber.send(event);
            } catch (Exception e) {
                // 确认卡等阻塞性事件在订阅者已死时即丢（2026-12-08 事故）：留痕否则无线索
                log.warn("SSE 非文本事件发送失败，订阅者已移除: {}", e.getMessage());
                subscribers.remove(subscriber);
            }
        }
    }

    /**
     * 过程事件广播（快照登记 + 广播）：round/progress/round_stat/tool_call/tool_result/thinking
     * 走此通道。快照键=事件 id（见 {@link #processSnapshots}）：round/progress 无 id 的用
     * 事件名当 key（覆盖式，只留最新一条）；tool_call→tool_result 按 id 配对（result 抹掉 call）；
     * thinking 单调递增但前端按文本累积，只保留最新一条即可续播（重放后 owner/观看端一致）。
     */
    void sendProcess(String snapshotKey, SseEmitter.SseEventBuilder event) {
        synchronized (bufferLock) {
            processSnapshots.put(snapshotKey, event);
        }
        send(event);
    }

    /** 流结束：完成所有订阅者。此后 join 一律拒绝。 */
    void completeAll() {
        synchronized (bufferLock) {
            closed = true;
            buffered.clear();
            pending.clear();
            processSnapshots.clear();
        }
        for (SseEmitter subscriber : subscribers) {
            try {
                subscriber.complete();
            } catch (Exception ignored) {}
        }
        subscribers.clear();
    }

    private void drop(SseEmitter emitter) {
        subscribers.remove(emitter);
        buffered.remove(emitter);
        pending.remove(emitter);
    }
}
