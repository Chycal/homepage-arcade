package com.homepage.aibattle;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

/**
 * AI 对战 WebSocket 入口：/ws/aibattle
 *
 * <p>与五子棋、拉斯维加斯的端点互相独立。身份不在握手时确定，
 * 而是由客户端发来的 join 消息里携带 JWT，服务端校验后才认人
 * （与拉斯维加斯房间的做法一致）。
 */
@Component
public class AiBattleWebSocketHandler implements WebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(AiBattleWebSocketHandler.class);

    private final AiBattleRoomRegistry registry;

    public AiBattleWebSocketHandler(AiBattleRoomRegistry registry) {
        this.registry = registry;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        room().handleConnect(session);
    }

    @Override
    public void handleMessage(WebSocketSession session, WebSocketMessage<?> message) {
        if (message instanceof TextMessage) {
            room().handleMessage(session, ((TextMessage) message).getPayload());
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable ex) {
        log.warn("AI 对战 WS 传输错误 {}: {}", session.getId(), ex.getMessage());
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        room().handleDisconnect(session);
    }

    @Override
    public boolean supportsPartialMessages() {
        return false;
    }

    private AiBattleRoom room() {
        return registry.room(null);
    }
}
