package com.homepage.aibattle;

import com.homepage.config.JwtUtil;
import org.springframework.stereotype.Component;

/**
 * AI 对战房间注册表。
 *
 * <p>本版本只开一个房间。之所以还是包一层注册表而不是直接暴露
 * {@link AiBattleRoom} 单例：将来要多房间时只需在这里按 roomCode 建房间，
 * WebSocket 处理器与房间本身都不用改。
 */
@Component
public class AiBattleRoomRegistry {

    /** 默认（也是唯一）房间号 */
    public static final String DEFAULT_ROOM = "default";

    private final AiBattleRoom room;

    public AiBattleRoomRegistry(AiBattleSettings settings, ScriptStore scriptStore, JwtUtil jwtUtil) {
        this.room = new AiBattleRoom(DEFAULT_ROOM, settings, scriptStore, jwtUtil);
    }

    /** 取得房间；当前忽略 roomCode */
    public AiBattleRoom room(String roomCode) {
        return room;
    }
}
