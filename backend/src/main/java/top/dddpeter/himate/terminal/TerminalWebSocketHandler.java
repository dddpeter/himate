package top.dddpeter.himate.terminal;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;

import top.dddpeter.himate.auth.AuthService;

import top.dddpeter.himate.tools.ShellSettings;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 终端 WS 端点（PLAN-TERMINAL）：{@code /api/v1/himate/terminal/ws}。
 *
 * <p>协议（JSON 文本帧，见 README 终端章节）：
 * <ul>
 *   <li>上行：{@code {type:"auth",token}} → {@code {type:"input",data}} → {@code {type:"resize",cols,rows}}</li>
 *   <li>下行：{@code {type:"auth",ok}} → {@code {type:"data",data}} → {@code {type:"exit",code}}</li>
 * </ul>
 *
 * <p><b>威胁模型</b>：终端 = 全权交互式 shell，鉴权必须严于普通接口。WS 握手无法带
 * Authorization header（浏览器 API 限制），AuthFilter 对该路径豁免 header 校验后，
 * 这里以「首条消息 auth」补位：未鉴权连接只活 {@link #AUTH_TIMEOUT_SECONDS} 秒即被
 * 关闭，且除 auth 外的任何消息直接拒绝；鉴权失败立即关闭。局域网模式（local-only
 * 关闭）下即便外部设备连上 WS，没有有效 JWT 依旧拿不到 shell。
 */
@Component
public class TerminalWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(TerminalWebSocketHandler.class);

    /** 未鉴权连接最长存活时间（秒）：防探测连接长挂。 */
    static final int AUTH_TIMEOUT_SECONDS = 5;

    /** 并发终端会话上限：面板场景用不到多个 tab，防 shell 被批量拉起。 */
    static final int MAX_SESSIONS = 8;

    /** 下行发送缓冲上限（字节）：终端刷屏超限即断开，防止堆内存被拖爆。 */
    private static final int SEND_BUFFER_LIMIT = 512 * 1024;

    private final AuthService authService;
    private final TerminalSettings terminalSettings;
    private final ShellSettings shellSettings;
    private final ScheduledExecutorService authTimeoutScheduler = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "terminal-auth-timeout");
        t.setDaemon(true);
        return t;
    });

    /** websocket session id → 已鉴权会话上下文。 */
    private final Map<String, BoundSession> sessions = new ConcurrentHashMap<>();

    public TerminalWebSocketHandler(AuthService authService, TerminalSettings terminalSettings,
                                    ShellSettings shellSettings) {
        this.authService = authService;
        this.terminalSettings = terminalSettings;
        this.shellSettings = shellSettings;
    }

    private static final class BoundSession {
        final ConcurrentWebSocketSessionDecorator sender;
        final TerminalSession terminal;
        final AtomicBoolean exitNotified = new AtomicBoolean(false);

        BoundSession(ConcurrentWebSocketSessionDecorator sender, TerminalSession terminal) {
            this.sender = sender;
            this.terminal = terminal;
        }
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession wsSession) {
        ScheduledFuture<?> timeout = authTimeoutScheduler.schedule(() -> {
            if (!sessions.containsKey(wsSession.getId())) {
                log.info("终端连接超时未鉴权，关闭: remote={}", wsSession.getRemoteAddress());
                closeQuietly(wsSession, CloseStatus.POLICY_VIOLATION);
            }
        }, AUTH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        wsSession.getAttributes().put("authTimeoutFuture", timeout);
    }

    @Override
    protected void handleTextMessage(WebSocketSession wsSession, TextMessage message) throws IOException {
        JSONObject msg;
        try {
            msg = JSON.parseObject(message.getPayload());
        } catch (Exception e) {
            closeQuietly(wsSession, CloseStatus.BAD_DATA);
            return;
        }
        String type = msg.getString("type");
        BoundSession bound = sessions.get(wsSession.getId());
        if (bound == null) {
            handleAuthMessage(wsSession, type, msg);
            return;
        }
        // 已鉴权后唯一允许的粘滞动作就是终端输入/尺寸同步
        if ("input".equals(type)) {
            bound.terminal.write(msg.getString("data"));
        } else if ("resize".equals(type)) {
            bound.terminal.resize(msg.getIntValue("cols"), msg.getIntValue("rows"));
        }
    }

    /** 处理首条 auth 消息；其余类型在未鉴权连接上一律拒绝。 */
    private void handleAuthMessage(WebSocketSession wsSession, String type, JSONObject msg) throws IOException {
        cancelAuthTimeout(wsSession);
        if (!"auth".equals(type)) {
            closeQuietly(wsSession, CloseStatus.POLICY_VIOLATION);
            return;
        }
        if (!authService.verifyToken(msg.getString("token"))) {
            log.info("终端连接鉴权失败，关闭: remote={}", wsSession.getRemoteAddress());
            safeSend(wsSession, "{\"type\":\"auth\",\"ok\":false}");
            closeQuietly(wsSession, CloseStatus.NOT_ACCEPTABLE);
            return;
        }
        // 总闸（拍板 Q2=默认关）：关闭时新建会话一律拒绝，明确告知去设置里开
        if (!terminalSettings.enabled()) {
            safeSend(wsSession, "{\"type\":\"auth\",\"ok\":false,\"error\":\"内嵌终端未启用（设置 → 本地工具）\"}");
            closeQuietly(wsSession, CloseStatus.NOT_ACCEPTABLE);
            return;
        }
        if (sessions.size() >= MAX_SESSIONS) {
            safeSend(wsSession, "{\"type\":\"auth\",\"ok\":false,\"error\":\"终端会话已达上限\"}");
            closeQuietly(wsSession, CloseStatus.SERVICE_OVERLOAD);
            return;
        }
        spawnTerminal(wsSession, msg.getString("sessionId"));
    }

    private void spawnTerminal(WebSocketSession wsSession, String sessionId) throws IOException {
        JSONObject ack = new JSONObject();
        ack.put("type", "auth");
        ack.put("ok", true);
        // 鉴权后先把 ack 发出去，PTY 输出才不至于抢在 ack 前造成前端乱序
        wsSession.sendMessage(new TextMessage(ack.toJSONString()));
        ConcurrentWebSocketSessionDecorator sender =
                new ConcurrentWebSocketSessionDecorator(wsSession, 5000, SEND_BUFFER_LIMIT);
        try {
            // cwd（拍板 D5）：会话归属项目且目录仍存在时用项目目录，否则全局默认——
            // 与 ShellTools 的会话感知口径一致，避免落在系统目录
            Path cwd = shellSettings.defaultCwd(sessionId);
            TerminalSession terminal = TerminalSession.spawn(80, 24, shellSettings.shell(),
                    cwd.toString(),
                    text -> send(sender, "data", text, null),
                    code -> notifyExit(sender, wsSession, code));
            sessions.put(wsSession.getId(), new BoundSession(sender, terminal));
            log.info("终端会话绑定: wsSession={} active={}", wsSession.getId(), sessions.size());
        } catch (IOException e) {
            log.error("PTY 拉起失败: {}", e.getMessage());
            safeSend(wsSession, "{\"type\":\"auth\",\"ok\":false,\"error\":\"终端进程启动失败\"}");
            closeQuietly(wsSession, CloseStatus.SERVER_ERROR);
        }
    }

    private void send(ConcurrentWebSocketSessionDecorator sender, String type, String data, String error) {
        JSONObject frame = new JSONObject();
        frame.put("type", type);
        if (data != null) {
            frame.put("data", data);
        }
        if (error != null) {
            frame.put("error", error);
        }
        try {
            sender.sendMessage(new TextMessage(frame.toJSONString()));
        } catch (IOException e) {
            log.debug("终端下行发送失败（连接已断）: {}", e.getMessage());
        }
    }

    private void notifyExit(ConcurrentWebSocketSessionDecorator sender, WebSocketSession wsSession, int code) {
        BoundSession bound = sessions.get(wsSession.getId());
        if (bound == null || !bound.exitNotified.compareAndSet(false, true)) {
            return; // reader/watch 双路径退出，只通知一次
        }
        send(sender, "exit", null, String.valueOf(code));
        sessions.remove(wsSession.getId());
    }

    @Override
    public void afterConnectionClosed(WebSocketSession wsSession, CloseStatus status) {
        cancelAuthTimeout(wsSession);
        BoundSession bound = sessions.remove(wsSession.getId());
        if (bound != null) {
            bound.terminal.destroy();
            log.info("终端会话关闭: wsSession={} active={}", wsSession.getId(), sessions.size());
        }
    }

    private void cancelAuthTimeout(WebSocketSession wsSession) {
        Object future = wsSession.getAttributes().get("authTimeoutFuture");
        if (future instanceof ScheduledFuture<?> sf) {
            sf.cancel(false);
        }
    }

    private void safeSend(WebSocketSession wsSession, String payload) {
        try {
            wsSession.sendMessage(new TextMessage(payload));
        } catch (IOException e) {
            log.debug("终端 ack 发送失败（连接已断）: {}", e.getMessage());
        }
    }

    private void closeQuietly(WebSocketSession wsSession, CloseStatus status) {
        try {
            wsSession.close(status);
        } catch (IOException e) {
            log.debug("终端连接关闭异常（忽略）: {}", e.getMessage());
        }
    }
}
