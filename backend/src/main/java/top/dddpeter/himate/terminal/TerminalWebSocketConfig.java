package top.dddpeter.himate.terminal;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

/**
 * 终端 WS 装配（PLAN-TERMINAL）：端点 {@code /api/v1/himate/terminal/ws}。
 *
 * <p>容器文本缓冲上限与 handler 的下行发送限流（512KB）对齐：终端刷屏时下行靠
 * {@code ConcurrentWebSocketSessionDecorator} 限流，上行（键盘输入）本就很小，
 * 缓冲上限只是防御性兜底。该路径在 {@code AuthFilter} 豁免 header 校验（浏览器
 * WS API 无法带 Authorization header），鉴权由 handler 的首条消息补位——未鉴权
 * 连接 5 秒即断，安全口径见 {@link TerminalWebSocketHandler} 类注释。
 * allowOrigins 用 {@code *}：端口段动态（18089–18098）无法穷举 Origin 白名单，
 * 来源面由 LocalOnlyFilter 在 HTTP 层收口（仅回环/局域网绑定策略）。
 */
@Configuration
@EnableWebSocket
public class TerminalWebSocketConfig implements WebSocketConfigurer {

    /** 终端 WS 端点路径（AuthFilter 豁免与前端连接使用同一常量值）。 */
    public static final String WS_PATH = "/api/v1/himate/terminal/ws";

    private final TerminalWebSocketHandler handler;

    public TerminalWebSocketConfig(TerminalWebSocketHandler handler) {
        this.handler = handler;
    }

    @Bean
    public ServletServerContainerFactoryBean createWebSocketContainer() {
        ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
        container.setMaxTextMessageBufferSize(512 * 1024);
        container.setMaxSessionIdleTimeout(0L); // 终端长连：闲置不断开，由 PTY 退出/前端关闭驱动生命周期
        return container;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, WS_PATH).setAllowedOrigins("*");
    }
}
