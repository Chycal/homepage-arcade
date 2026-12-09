package com.homepage.aibattle;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homepage.config.JwtUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;

/**
 * AI 对战单房间。
 *
 * <p>两名玩家各自上传 Lua 脚本、都点准备后开打，服务端逐步驱动对局并把每一步
 * 广播给房间里的所有人。
 *
 * <p>本类只做「房间状态机 + 广播」，真正的执行在 {@link MatchOrchestrator}：
 * 它起两个受限子进程，一人一个，谁失控谁死，不会牵连对手，也不会牵连主站。
 *
 * <p>并发约束：本房间同时只跑一场对局。每场两个子进程约 200MB，服务器只有
 * 1.3GB 且无 swap，放开并发会把主站一起拖死。对局进行中新的开局请求会被拒绝。
 */
public class AiBattleRoom {

    private static final Logger log = LoggerFactory.getLogger(AiBattleRoom.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 同时在场人数上限 */
    private static final int MAX_MEMBERS = 2;

    /** 房间阶段 */
    public enum Phase {
        /** 等人、等上传 */
        LOBBY,
        /** 双方都已选脚本，等待准备 */
        READY,
        /** 对局进行中 */
        PLAYING,
        /** 已结束，可重开 */
        FINISHED
    }

    /** 一名成员 */
    private static final class Member {

        final String key;
        final Long userId;
        final String username;
        WebSocketSession session;
        boolean connected = true;
        String scriptId;
        String scriptName;
        boolean ready;

        Member(String key, Long userId, String username, WebSocketSession session) {
            this.key = key;
            this.userId = userId;
            this.username = username;
            this.session = session;
        }
    }

    private final String roomCode;
    private final AiBattleSettings settings;
    private final ScriptStore scriptStore;
    private final JwtUtil jwtUtil;

    /** 成员，按加入顺序；顺序决定谁是 A 方 */
    private final Map<String, Member> members = new LinkedHashMap<>();
    private final Map<String, String> sessionToKey = new LinkedHashMap<>();

    private Phase phase = Phase.LOBBY;
    private int[][] board = new int[Sandbox.SIZE][Sandbox.SIZE];
    private int[] lastMove;
    private int moveNo;
    /** 本局棋谱，每项 {row, col, player}；供前端列出每一手 */
    private final List<int[]> history = new ArrayList<>();
    private MatchOrchestrator.Result result;

    /** 本局 A 方是否执黑（开局时随机，消除固定先手优势） */
    private boolean aIsBlack = true;

    /** 正在跑的对局；用于断线时提前终止 */
    private volatile MatchOrchestrator running;
    /** 需要提前终止时的原因（如对手断线） */
    private volatile String abortReason;
    /** 提前终止时该判负的一方（"A" / "B"） */
    private volatile String abortLoser;

    private final ExecutorService matchExecutor;

    public AiBattleRoom(String roomCode, AiBattleSettings settings,
                        ScriptStore scriptStore, JwtUtil jwtUtil) {
        this.roomCode = roomCode;
        this.settings = settings;
        this.scriptStore = scriptStore;
        this.jwtUtil = jwtUtil;
        // 必须在 roomCode 赋值之后创建：这里的线程名用到了它
        this.matchExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "aibattle-match-" + roomCode);
            t.setDaemon(true);
            return t;
        });
    }

    // ==================== 连接生命周期 ====================

    public void handleConnect(WebSocketSession session) {
        // 身份在 join 消息里用 JWT 解析，这里只记连接
        log.debug("[{}] 连接 {}", roomCode, session.getId());
    }

    public void handleDisconnect(WebSocketSession session) {
        MatchOrchestrator toClose = null;
        synchronized (this) {
            String key = sessionToKey.remove(session.getId());
            if (key == null) {
                return;
            }
            Member m = members.get(key);
            if (m == null) {
                return;
            }
            m.connected = false;
            m.session = null;

            if (phase == Phase.PLAYING) {
                // 断线即认输：整局没必要继续，直接终止
                String side = sideOf(m);
                abortReason = m.username + " 断线，判负";
                abortLoser = side;
                toClose = running;
            } else {
                // 非对局阶段直接清出房间，避免占着座位
                members.remove(key);
                refreshPhase();
            }

            // 人都走光了就把房间恢复成初始态。否则下一个进来的人会看到
            // 上一局的残局，而且因为阶段还停在 FINISHED，上传脚本的入口是隐藏的，
            // 单人房间里会卡住什么都做不了。
            if (members.isEmpty()) {
                resetStateLocked();
            }
            broadcastStateLocked();
        }
        if (toClose != null) {
            toClose.close();
        }
    }

    // ==================== 消息入口 ====================

    public void handleMessage(WebSocketSession session, String payload) {
        Map<String, Object> message;
        try {
            message = MAPPER.readValue(payload, Map.class);
        } catch (Exception e) {
            sendError(session, "消息格式错误");
            return;
        }
        String type = str(message.get("type"));
        if (type == null) {
            sendError(session, "缺少消息类型");
            return;
        }
        try {
            switch (type) {
                case "join":
                    onJoin(session, message);
                    break;
                case "select_script":
                    onSelectScript(session, message);
                    break;
                case "ready":
                    onReady(session);
                    break;
                case "restart":
                    onRestart(session);
                    break;
                case "leave":
                    handleDisconnect(session);
                    break;
                case "state":
                    synchronized (this) {
                        sendStateLocked(session);
                    }
                    break;
                default:
                    sendError(session, "未知消息类型: " + type);
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            sendError(session, e.getMessage());
        } catch (Exception e) {
            log.warn("[{}] 处理 {} 失败: {}", roomCode, type, e.toString());
            sendError(session, "服务器处理失败");
        }
    }

    // ==================== 消息处理 ====================

    private void onJoin(WebSocketSession session, Map<String, Object> message) {
        String token = str(message.get("token"));
        Long userId = null;
        String username = null;
        if (token != null && !token.isEmpty()) {
            try {
                userId = jwtUtil.getUserIdFromToken(token);
                username = jwtUtil.extractUsername(token);
            } catch (Exception ignored) {
                // token 无效按未登录处理
            }
        }
        if (userId == null) {
            throw new IllegalArgumentException("请先登录再进入 AI 对战");
        }

        synchronized (this) {
            String key = "u:" + userId;
            Member existing = members.get(key);
            if (existing != null) {
                // 重连：换掉旧连接
                if (existing.session != null) {
                    sessionToKey.remove(existing.session.getId());
                }
                existing.session = session;
                existing.connected = true;
                sessionToKey.put(session.getId(), key);
            } else {
                if (phase == Phase.PLAYING) {
                    throw new IllegalArgumentException("对局进行中，暂时无法加入");
                }
                if (members.size() >= MAX_MEMBERS) {
                    throw new IllegalArgumentException("房间已满（仅限 2 人）");
                }
                Member m = new Member(key, userId, username, session);
                members.put(key, m);
                sessionToKey.put(session.getId(), key);
                log.info("[{}] {} 加入（共 {} 人）", roomCode, username, members.size());
            }
            refreshPhase();
            broadcastStateLocked();

            // 单独告知本方身份：state 是广播用的，里面不区分「你是谁」
            Map<String, Object> ack = new LinkedHashMap<>();
            ack.put("type", "joined");
            ack.put("userId", userId);
            ack.put("roomCode", roomCode);
            sendTo(session, ack);
        }
    }

    private void onSelectScript(WebSocketSession session, Map<String, Object> message) {
        synchronized (this) {
            Member m = requireMember(session);
            requireNotPlaying();
            String scriptId = str(message.get("scriptId"));
            ScriptStore.Script script = scriptStore.find(m.userId, scriptId);
            if (script == null) {
                throw new IllegalArgumentException("脚本不存在或已过期，请重新上传");
            }
            m.scriptId = script.id;
            m.scriptName = script.filename;
            m.ready = false;
            refreshPhase();
            broadcastStateLocked();
        }
    }

    private void onReady(WebSocketSession session) {
        synchronized (this) {
            Member m = requireMember(session);
            requireNotPlaying();
            if (m.scriptId == null) {
                throw new IllegalArgumentException("请先上传并选择脚本");
            }
            m.ready = !m.ready;
            refreshPhase();
            broadcastStateLocked();
        }
    }

    private void onRestart(WebSocketSession session) {
        synchronized (this) {
            requireMember(session);
            if (phase == Phase.PLAYING) {
                throw new IllegalArgumentException("对局进行中，无法重开");
            }
            resetStateLocked();
            refreshPhase();
            broadcastStateLocked();
        }
    }

    // ==================== 开局 ====================

    /** 双方都准备好后自动开打 */
    private void maybeStart() {
        MatchOrchestrator.Config config;
        Path dir;
        Path scriptA;
        Path scriptB;
        String nameA;
        String nameB;
        boolean blackForA;

        synchronized (this) {
            if (phase != Phase.READY || members.size() != MAX_MEMBERS) {
                return;
            }
            List<Member> list = new ArrayList<>(members.values());
            for (Member m : list) {
                if (!m.ready || m.scriptId == null) {
                    return;
                }
            }
            if (running != null) {
                return;
            }

            ScriptStore.Script sa = scriptStore.find(list.get(0).userId, list.get(0).scriptId);
            ScriptStore.Script sb = scriptStore.find(list.get(1).userId, list.get(1).scriptId);
            if (sa == null || sb == null) {
                broadcastStateLocked();
                throw new IllegalArgumentException("脚本已过期，请重新上传");
            }

            try {
                dir = Files.createTempDirectory("aibattle-");
                relaxPermissions(dir, "rwxr-xr-x");
                scriptA = writeScript(dir, "a.lua", sa.source);
                scriptB = writeScript(dir, "b.lua", sb.source);
            } catch (IOException e) {
                throw new IllegalStateException("无法准备脚本文件: " + e.getMessage());
            }

            config = settings.toConfig();
            blackForA = ThreadLocalRandom.current().nextBoolean();
            aIsBlack = blackForA;
            nameA = list.get(0).username;
            nameB = list.get(1).username;

            phase = Phase.PLAYING;
            board = new int[Sandbox.SIZE][Sandbox.SIZE];
            lastMove = null;
            moveNo = 0;
            history.clear();
            result = null;
            abortReason = null;
            abortLoser = null;
            broadcastStateLocked();

            Path finalDir = dir;
            Path finalA = scriptA;
            Path finalB = scriptB;
            String finalNameA = nameA;
            String finalNameB = nameB;

            matchExecutor.submit(() -> runMatch(finalDir, finalA, finalB, config, finalNameA, finalNameB));
        }
    }

    private void runMatch(Path dir, Path scriptA, Path scriptB,
                          MatchOrchestrator.Config config, String nameA, String nameB) {
        MatchOrchestrator orchestrator = null;
        MatchOrchestrator.Result r;
        try {
            orchestrator = new MatchOrchestrator(scriptA, scriptB, config);
            synchronized (this) {
                running = orchestrator;
            }
            MatchOrchestrator.MoveListener listener = new MatchOrchestrator.MoveListener() {
                @Override
                public void onMove(int[][] b, int player, int row, int col, int no,
                                   java.util.List<String> logs) {
                    // 直播节奏：睡在锁外，避免阻塞 WS 线程
                    sleepQuietly(settings.stepDelayMs);
                    synchronized (AiBattleRoom.this) {
                        board = copyBoard(b);
                        lastMove = new int[]{row, col};
                        moveNo = no;
                        history.add(new int[]{row, col, player});
                        Map<String, Object> step = new LinkedHashMap<>();
                        step.put("type", "step");
                        step.put("row", row);
                        step.put("col", col);
                        step.put("player", player);
                        step.put("moveNo", no);
                        step.put("board", boardAsList(b));
                        if (logs != null && !logs.isEmpty()) {
                            step.put("logs", new ArrayList<>(logs));
                        }
                        broadcastLocked(step);
                    }
                }
            };
            r = orchestrator.play(aIsBlack, listener);
        } catch (Exception e) {
            log.warn("[{}] 对局异常: {}", roomCode, e.toString());
            r = new MatchOrchestrator.Result();
            r.finished = true;
            r.forfeitSide = null;
            r.reason = "对局启动失败: " + e.getMessage();
            r.winner = 0;
        } finally {
            if (orchestrator != null) {
                orchestrator.close();
            }
            cleanup(dir);
        }

        synchronized (this) {
            running = null;
            // 断线导致的提前终止，以人工判负为准，覆盖编排器给出的结果
            if (abortReason != null) {
                r.finished = true;
                r.forfeitSide = abortLoser;
                r.reason = abortReason;
                r.winner = "A".equals(abortLoser) ? MatchOrchestrator.WHITE : MatchOrchestrator.BLACK;
            }
            result = r;
            phase = Phase.FINISHED;
            for (Member m : members.values()) {
                m.ready = false;
            }
            broadcastStateLocked();
        }
        log.info("[{}] 对局结束: {} ({} vs {})", roomCode, r, nameA, nameB);
    }

    // ==================== 状态与广播 ====================

    private void refreshPhase() {
        if (phase == Phase.PLAYING || phase == Phase.FINISHED) {
            return;
        }
        boolean allHaveScripts = !members.isEmpty();
        for (Member m : members.values()) {
            if (m.scriptId == null) {
                allHaveScripts = false;
                break;
            }
        }
        phase = allHaveScripts ? Phase.READY : Phase.LOBBY;
    }

    /** 把对局相关状态清空，只保留成员。调用方需持有本对象的锁 */
    private void resetStateLocked() {
        phase = Phase.LOBBY;
        board = new int[Sandbox.SIZE][Sandbox.SIZE];
        lastMove = null;
        moveNo = 0;
        history.clear();
        result = null;
        abortReason = null;
        abortLoser = null;
        for (Member m : members.values()) {
            m.ready = false;
        }
    }

    private void broadcastStateLocked() {
        broadcastLocked(statePayload());
        // 双方齐了且都准备好，自动开打
        if (phase == Phase.READY && members.size() == MAX_MEMBERS) {
            boolean allReady = true;
            for (Member m : members.values()) {
                if (!m.ready) {
                    allReady = false;
                    break;
                }
            }
            if (allReady) {
                // maybeStart 会重入本方法，用独立线程避免在锁内做重活
                matchExecutor.submit(this::startSafely);
            }
        }
    }

    /** 在独立的匹配线程里触发开局，避免在广播调用栈里做文件 IO 与进程创建 */
    private void startSafely() {
        try {
            maybeStart();
        } catch (RuntimeException e) {
            log.warn("[{}] 开局失败: {}", roomCode, e.toString());
        }
    }

    private Map<String, Object> statePayload() {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("type", "state");
        msg.put("phase", phase.name());
        msg.put("roomCode", roomCode);

        List<Map<String, Object>> list = new ArrayList<>();
        int idx = 0;
        for (Member m : members.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("userId", m.userId);
            item.put("username", m.username);
            item.put("ready", m.ready);
            item.put("connected", m.connected);
            item.put("scriptName", m.scriptName);
            if (phase == Phase.PLAYING || phase == Phase.FINISHED) {
                boolean isA = idx == 0;
                item.put("color", (isA == aIsBlack)
                        ? MatchOrchestrator.BLACK : MatchOrchestrator.WHITE);
            }
            list.add(item);
            idx++;
        }
        msg.put("members", list);
        msg.put("maxMembers", MAX_MEMBERS);
        msg.put("board", boardAsList(board));
        msg.put("moveNo", moveNo);
        if (!history.isEmpty()) {
            List<Map<String, Object>> hist = new ArrayList<>();
            for (int[] mv : history) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("row", mv[0]);
                item.put("col", mv[1]);
                item.put("player", mv[2]);
                hist.add(item);
            }
            msg.put("history", hist);
        }
        if (lastMove != null) {
            Map<String, Object> lm = new LinkedHashMap<>();
            lm.put("row", lastMove[0]);
            lm.put("col", lastMove[1]);
            msg.put("lastMove", lm);
        }
        if (result != null) {
            Map<String, Object> rs = new LinkedHashMap<>();
            rs.put("winner", result.winner);
            rs.put("moves", result.moves);
            rs.put("forfeitSide", result.forfeitSide);
            rs.put("reason", result.reason);
            rs.put("avgReplyMs", result.moves == 0 ? 0 : result.totalReplyMs / result.moves);
            msg.put("result", rs);
        }
        return msg;
    }

    private void sendStateLocked(WebSocketSession session) {
        sendTo(session, statePayload());
    }

    private void broadcastLocked(Map<String, Object> message) {
        String text;
        try {
            text = MAPPER.writeValueAsString(message);
        } catch (Exception e) {
            return;
        }
        for (Member m : members.values()) {
            if (m.session == null || !m.session.isOpen()) {
                continue;
            }
            try {
                m.session.sendMessage(new TextMessage(text));
            } catch (Exception e) {
                // isOpen() 与 sendMessage() 之间存在竞态：连接可能刚好在此刻关闭，
                // 此时 Spring 抛的是 IllegalStateException（不是 IOException）。
                // 两个都要接住，否则每次断线都会往日志里打一串未捕获异常。
                log.debug("[{}] 发送失败 {}: {}", roomCode, m.username, e.getMessage());
            }
        }
    }

    private void sendTo(WebSocketSession session, Map<String, Object> message) {
        try {
            session.sendMessage(new TextMessage(MAPPER.writeValueAsString(message)));
        } catch (Exception e) {
            log.debug("[{}] 发送失败: {}", roomCode, e.getMessage());
        }
    }

    private void sendError(WebSocketSession session, String text) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("type", "error");
        msg.put("message", text == null ? "操作失败" : text);
        sendTo(session, msg);
    }

    // ==================== 工具 ====================

    private Member requireMember(WebSocketSession session) {
        String key = sessionToKey.get(session.getId());
        if (key == null) {
            throw new IllegalArgumentException("请先加入房间");
        }
        Member m = members.get(key);
        if (m == null) {
            throw new IllegalArgumentException("请先加入房间");
        }
        m.session = session;
        m.connected = true;
        return m;
    }

    private void requireNotPlaying() {
        if (phase == Phase.PLAYING) {
            throw new IllegalArgumentException("对局进行中，无法修改");
        }
    }

    /** 成员在本次对局中执的棋色 */
    private String sideOf(Member m) {
        int idx = new ArrayList<>(members.keySet()).indexOf(m.key);
        boolean isA = idx == 0;
        return (isA == aIsBlack) ? "A" : "B";
    }

    private static int[][] copyBoard(int[][] src) {
        int[][] copy = new int[src.length][];
        for (int i = 0; i < src.length; i++) {
            copy[i] = src[i].clone();
        }
        return copy;
    }

    private static List<List<Integer>> boardAsList(int[][] b) {
        List<List<Integer>> out = new ArrayList<>(b.length);
        for (int[] row : b) {
            List<Integer> r = new ArrayList<>(row.length);
            for (int v : row) {
                r.add(v);
            }
            out.add(r);
        }
        return out;
    }

    private static void sleepQuietly(long ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Path writeScript(Path dir, String name, String source) throws IOException {
        Path f = dir.resolve(name);
        Files.write(f, source.getBytes(StandardCharsets.UTF_8));
        relaxPermissions(f, "rw-r--r--");
        return f;
    }

    /**
     * 放宽权限以便降权子进程能读到文件。
     * 非 POSIX 文件系统（如本地 Windows 开发）直接跳过。
     */
    private static void relaxPermissions(Path path, String perms) {
        try {
            Set<PosixFilePermission> set = PosixFilePermissions.fromString(perms);
            Files.setPosixFilePermissions(path, set);
        } catch (UnsupportedOperationException | IOException ignored) {
            // 非 POSIX 环境忽略
        }
    }

    private static void cleanup(Path dir) {
        if (dir == null) {
            return;
        }
        try {
            Files.deleteIfExists(dir.resolve("a.lua"));
            Files.deleteIfExists(dir.resolve("b.lua"));
            Files.deleteIfExists(dir.resolve("check.lua"));
            Files.deleteIfExists(dir);
        } catch (IOException ignored) {
            // 清理失败不影响对局结果
        }
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    /** 供测试与运维观察：房间当前阶段 */
    public Phase phase() {
        synchronized (this) {
            return phase;
        }
    }
}
