package com.homepage.aibattle;

import com.homepage.config.JwtUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 房间状态机测试：加入、座位上限、脚本归属、准备与阶段流转。
 *
 * <p>不覆盖真正开打——那会拉起两个 JVM，属于
 * {@link MatchOrchestratorTest} 的范围。这里只验证「能不能正确走到开局前」。
 */
class AiBattleRoomTest {

    private static final String VALID =
            "function move(state) return { row = 8, col = 8 } end";

    private ScriptStore store;
    private AiBattleRoom room;

    @BeforeEach
    void setUp() {
        store = new ScriptStore();
        JwtUtil jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("token-1")).thenReturn(1L);
        when(jwt.extractUsername("token-1")).thenReturn("alice");
        when(jwt.getUserIdFromToken("token-2")).thenReturn(2L);
        when(jwt.extractUsername("token-2")).thenReturn("bob");
        when(jwt.getUserIdFromToken("token-3")).thenReturn(3L);
        when(jwt.extractUsername("token-3")).thenReturn("carol");
        // 注意：不要再加 any() 的兜底 stub。Mockito 里后加的 stub 会覆盖先加的，
        // any() 同样匹配 "token-1"，那样所有登录都会失败。
        // 另外 Mockito 对包装类型 Long 的默认返回值是 0L 而不是 null，
        // 所以「无效 token」必须显式 stub 成 null，否则会被当成 userId=0 的已登录用户。
        when(jwt.getUserIdFromToken("invalid")).thenReturn(null);

        AiBattleSettings settings = new AiBattleSettings();
        settings.budgetMs = 100;
        settings.heapMb = 48;
        settings.stepDelayMs = 0;

        room = new AiBattleRoom("test", settings, store, jwt);
    }

    private WebSocketSession session(String id) {
        WebSocketSession s = mock(WebSocketSession.class);
        when(s.getId()).thenReturn(id);
        when(s.isOpen()).thenReturn(true);
        // sendMessage 是 void，Mockito 默认即为空实现，不需要 stub
        return s;
    }

    private List<String> sentTexts(WebSocketSession s) {
        ArgumentCaptor<TextMessage> captor = ArgumentCaptor.forClass(TextMessage.class);
        try {
            org.mockito.Mockito.verify(s, org.mockito.Mockito.atLeast(0))
                    .sendMessage(captor.capture());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return captor.getAllValues().stream()
                .map(TextMessage::getPayload)
                .collect(java.util.stream.Collectors.toList());
    }

    @Test
    @DisplayName("未登录不能加入")
    void joinRequiresLogin() {
        WebSocketSession s = session("s1");
        room.handleMessage(s, "{\"type\":\"join\",\"token\":\"invalid\"}");

        assertThat(sentTexts(s)).anyMatch(t -> t.contains("请先登录"));
    }

    @Test
    @DisplayName("房间最多两人，第三人被拒")
    void rejectsThirdMember() {
        WebSocketSession s1 = session("s1");
        WebSocketSession s2 = session("s2");
        WebSocketSession s3 = session("s3");

        room.handleMessage(s1, "{\"type\":\"join\",\"token\":\"token-1\"}");
        room.handleMessage(s2, "{\"type\":\"join\",\"token\":\"token-2\"}");
        room.handleMessage(s3, "{\"type\":\"join\",\"token\":\"token-3\"}");

        assertThat(sentTexts(s3)).anyMatch(t -> t.contains("房间已满"));
    }

    @Test
    @DisplayName("加入后收到自己的 userId")
    void joinAckCarriesIdentity() {
        WebSocketSession s1 = session("s1");
        room.handleMessage(s1, "{\"type\":\"join\",\"token\":\"token-1\"}");

        assertThat(sentTexts(s1)).anyMatch(t -> t.contains("\"userId\":1"));
    }

    @Test
    @DisplayName("不能选用别人的脚本")
    void cannotSelectOthersScript() {
        String idOfAlice = store.put(1L, "alice.lua", VALID);

        WebSocketSession s2 = session("s2");
        room.handleMessage(s2, "{\"type\":\"join\",\"token\":\"token-2\"}");
        room.handleMessage(s2, "{\"type\":\"select_script\",\"scriptId\":\"" + idOfAlice + "\"}");

        assertThat(sentTexts(s2)).anyMatch(t -> t.contains("脚本不存在"));
    }

    @Test
    @DisplayName("没有选脚本时不能准备")
    void cannotReadyWithoutScript() {
        WebSocketSession s1 = session("s1");
        room.handleMessage(s1, "{\"type\":\"join\",\"token\":\"token-1\"}");
        room.handleMessage(s1, "{\"type\":\"ready\"}");

        assertThat(sentTexts(s1)).anyMatch(t -> t.contains("请先上传并选择脚本"));
    }

    @Test
    @DisplayName("双方都选好脚本后进入 READY 阶段")
    void bothHaveScriptsBecomesReady() {
        String a = store.put(1L, "alice.lua", VALID);
        String b = store.put(2L, "bob.lua", VALID);

        WebSocketSession s1 = session("s1");
        WebSocketSession s2 = session("s2");
        room.handleMessage(s1, "{\"type\":\"join\",\"token\":\"token-1\"}");
        room.handleMessage(s2, "{\"type\":\"join\",\"token\":\"token-2\"}");
        room.handleMessage(s1, "{\"type\":\"select_script\",\"scriptId\":\"" + a + "\"}");
        room.handleMessage(s2, "{\"type\":\"select_script\",\"scriptId\":\"" + b + "\"}");

        assertThat(room.phase()).isEqualTo(AiBattleRoom.Phase.READY);
    }

    @Test
    @DisplayName("非对局阶段离开会释放座位")
    void leaveFreesSeat() {
        WebSocketSession s1 = session("s1");
        room.handleMessage(s1, "{\"type\":\"join\",\"token\":\"token-1\"}");
        room.handleDisconnect(s1);

        // 座位空出来后，第三个人可以进来
        WebSocketSession s3 = session("s3");
        room.handleMessage(s3, "{\"type\":\"join\",\"token\":\"token-3\"}");
        assertThat(sentTexts(s3)).noneMatch(t -> t.contains("房间已满"));
    }
}
