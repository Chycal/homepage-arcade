package com.homepage.aibattle;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 一场对局的编排器（父进程侧，充当裁判）。
 *
 * <p>职责很明确：起两个受限子进程、轮流把局面发过去、校验回来的着法、
 * 判定胜负与超时。它不信任子进程的任何输出——坐标必须界内且落在空点上，
 * 否则直接判负。
 *
 * <p>为什么一人一个子进程而不是一场一个：某个脚本内存爆炸时只会死掉
 * 自己那个进程，对手的进程与对局状态完全不受影响，判负归因也干净。
 * 代价是每场约 2 份 JVM 开销，因此并发数必须由调用方严格控制。
 *
 * <p>本类不做房间、不做 WebSocket、不碰数据库——那些是房间层的事。
 */
public final class MatchOrchestrator implements AutoCloseable {

    /** 棋盘边长 */
    public static final int SIZE = Sandbox.SIZE;

    /** 空点 */
    public static final int EMPTY = 0;

    /** 黑棋 */
    public static final int BLACK = 1;

    /** 白棋 */
    public static final int WHITE = 2;

    /** 四个检测方向 */
    private static final int[][] DIRS = {{0, 1}, {1, 0}, {1, 1}, {1, -1}};

    /** 子进程退出标记（读线程读到 EOF 时投入队列） */
    private static final String EOF_MARK = "\u0000EOF";

    /** 启动握手超时 */
    private static final long STARTUP_TIMEOUT_MS = 10_000L;

    private final Child childA;
    private final Child childB;
    private final long budgetMs;
    private final long replyTimeoutMs;

    /**
     * 启动两个子进程。
     *
     * @param scriptA  A 方脚本路径
     * @param scriptB  B 方脚本路径
     * @param budgetMs 单步预算（毫秒）
     * @param heapMb   每个子进程的堆上限（MB）
     */
    public MatchOrchestrator(Path scriptA, Path scriptB, long budgetMs, int heapMb)
            throws IOException {
        this.budgetMs = budgetMs;
        // 子进程自己会在预算到点时回 ERR，这里再多给一段用于进程调度与管道传输
        this.replyTimeoutMs = budgetMs + 1_500L;

        Child a = null;
        Child b = null;
        try {
            a = new Child(scriptA, budgetMs, heapMb);
            b = new Child(scriptB, budgetMs, heapMb);
        } catch (IOException | RuntimeException e) {
            if (a != null) {
                a.close();
            }
            if (b != null) {
                b.close();
            }
            throw e;
        }
        this.childA = a;
        this.childB = b;
    }

    /**
     * 打一局。
     *
     * @param aIsBlack A 方是否执黑先行
     */
    public Result play(boolean aIsBlack) {
        int[][] board = new int[SIZE][SIZE];
        Result result = new Result();
        int player = BLACK;
        int[] last = null;
        int moves = 0;

        while (moves < SIZE * SIZE) {
            boolean aTurn = (player == BLACK) == aIsBlack;
            Child cur = aTurn ? childA : childB;
            String side = aTurn ? "A" : "B";

            String payload = MatchRunner.TURN + " " + player + " " + moves + " "
                    + (last == null ? "0 0" : last[0] + " " + last[1]) + " "
                    + MatchRunner.encode(board);

            long t0 = System.nanoTime();
            String reply;
            try {
                cur.send(payload);
                reply = cur.awaitReply(replyTimeoutMs);
            } catch (IOException e) {
                return forfeit(result, aTurn, side, "与子进程通信失败: " + e.getMessage(), moves);
            }
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            result.maxReplyMs = Math.max(result.maxReplyMs, elapsedMs);
            result.totalReplyMs += elapsedMs;

            if (reply == null) {
                return forfeit(result, aTurn, side,
                        "超过 " + replyTimeoutMs + "ms 未响应，进程已强制终止", moves);
            }
            if (reply.equals(EOF_MARK)) {
                return forfeit(result, aTurn, side, "子进程已退出（可能因内存超限）", moves);
            }
            if (reply.startsWith(MatchRunner.ERR)) {
                return forfeit(result, aTurn, side, reply.substring(MatchRunner.ERR.length()).trim(), moves);
            }
            if (!reply.startsWith(MatchRunner.MOVE)) {
                return forfeit(result, aTurn, side, "无法解析的响应: " + reply, moves);
            }

            int[] mv = parseMove(reply);
            if (mv == null) {
                return forfeit(result, aTurn, side, "无法解析的坐标: " + reply, moves);
            }
            int row = mv[0];
            int col = mv[1];
            if (row < 1 || row > SIZE || col < 1 || col > SIZE) {
                return forfeit(result, aTurn, side, "坐标越界: (" + row + "," + col + ")", moves);
            }
            if (board[row - 1][col - 1] != EMPTY) {
                return forfeit(result, aTurn, side, "目标点已有棋子: (" + row + "," + col + ")", moves);
            }

            board[row - 1][col - 1] = player;
            last = mv;
            moves++;

            if (checkWin(board, row - 1, col - 1, player)) {
                result.winner = player;
                result.moves = moves;
                result.finished = true;
                return result;
            }
            player = (player == BLACK) ? WHITE : BLACK;
        }

        // 棋盘下满，平局（注意：现有五子棋房间没有平局判定，这里是新逻辑）
        result.winner = 0;
        result.moves = moves;
        result.finished = true;
        return result;
    }

    private Result forfeit(Result r, boolean aTurn, String side, String reason, int moves) {
        r.finished = true;
        r.moves = moves;
        r.forfeitSide = side;
        r.reason = reason;
        r.winner = aTurn ? WHITE : BLACK;
        return r;
    }

    private static int[] parseMove(String reply) {
        String[] f = reply.trim().split("\\s+");
        if (f.length < 3) {
            return null;
        }
        try {
            return new int[]{Integer.parseInt(f[1]), Integer.parseInt(f[2])};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean checkWin(int[][] board, int row, int col, int player) {
        for (int[] d : DIRS) {
            int cnt = 1;
            for (int i = 1; i < 5; i++) {
                int r = row + d[0] * i;
                int c = col + d[1] * i;
                if (r >= 0 && r < SIZE && c >= 0 && c < SIZE && board[r][c] == player) {
                    cnt++;
                } else {
                    break;
                }
            }
            for (int i = 1; i < 5; i++) {
                int r = row - d[0] * i;
                int c = col - d[1] * i;
                if (r >= 0 && r < SIZE && c >= 0 && c < SIZE && board[r][c] == player) {
                    cnt++;
                } else {
                    break;
                }
            }
            if (cnt >= 5) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void close() {
        childA.close();
        childB.close();
    }

    /**
     * 子进程通道：一行一条消息，用阻塞队列解耦，读线程永远不会卡住调用方。
     * 所有等待都带超时，超时即视为该方失败并由调用方强制终止进程。
     */
    static final class Child implements AutoCloseable {

        private final Process process;
        private final BufferedWriter stdin;
        private final BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        private final StringBuilder stderr = new StringBuilder();
        private volatile boolean closed;

        Child(Path script, long budgetMs, int heapMb) throws IOException {
            List<String> cmd = buildCommand(script, budgetMs, heapMb);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(false);
            this.process = pb.start();
            this.stdin = new BufferedWriter(
                    new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));

            startDrain(process.getInputStream(), lines);
            startDrain(process.getErrorStream(), stderr);

            String hello = awaitReply(STARTUP_TIMEOUT_MS);
            if (!MatchRunner.READY.equals(hello)) {
                String detail = hello == null ? "启动超时" : hello;
                String err = stderrTail();
                close();
                throw new IllegalStateException("脚本启动失败: " + detail
                        + (err.isEmpty() ? "" : " / stderr: " + err));
            }
        }

        private void startDrain(java.io.InputStream stream, Object sink) {
            Thread t = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (sink instanceof BlockingQueue) {
                            @SuppressWarnings("unchecked")
                            BlockingQueue<String> q = (BlockingQueue<String>) sink;
                            q.put(line);
                        } else {
                            StringBuilder sb = (StringBuilder) sink;
                            synchronized (sb) {
                                if (sb.length() < 4000) {
                                    sb.append(line).append('\n');
                                }
                            }
                        }
                    }
                } catch (IOException | InterruptedException ignored) {
                    // 进程被关闭时的正常路径
                } finally {
                    if (sink instanceof BlockingQueue) {
                        @SuppressWarnings("unchecked")
                        BlockingQueue<String> q = (BlockingQueue<String>) sink;
                        q.offer(EOF_MARK);
                    }
                }
            }, "aibattle-child-drain");
            t.setDaemon(true);
            t.start();
        }

        private String stderrTail() {
            synchronized (stderr) {
                return stderr.toString().trim();
            }
        }

        void send(String line) throws IOException {
            stdin.write(line);
            stdin.write('\n');
            stdin.flush();
        }

        /** 等待一行响应；超时或进程结束返回 null / EOF 标记 */
        String awaitReply(long timeoutMs) {
            try {
                return lines.poll(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                stdin.write(MatchRunner.QUIT);
                stdin.write('\n');
                stdin.flush();
            } catch (IOException ignored) {
                // 进程可能已经死了
            }
            try {
                if (!process.waitFor(300, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
            try {
                stdin.close();
            } catch (IOException ignored) {
                // 忽略
            }
            process.destroyForcibly();
        }

        private static List<String> buildCommand(Path script, long budgetMs, int heapMb) {
            String javaBin = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
            String classpath = System.getProperty("aibattle.runner.classpath");
            if (classpath == null || classpath.isEmpty()) {
                classpath = System.getProperty("java.class.path");
            }
            List<String> cmd = new ArrayList<>(Arrays.asList(
                    javaBin,
                    "-Xmx" + heapMb + "m",
                    "-XX:+ExitOnOutOfMemoryError",
                    "-cp", classpath,
                    MatchRunner.class.getName(),
                    script.toAbsolutePath().toString(),
                    String.valueOf(budgetMs)));
            return cmd;
        }
    }

    /** 对局结果 */
    public static final class Result {

        /** 1 黑胜 / 2 白胜 / 0 平局 */
        public int winner;

        /** 总步数 */
        public int moves;

        /** 是否正常结束（false 表示调用方提前放弃） */
        public boolean finished;

        /** 判负方（"A" / "B"），无人判负时为 null */
        public String forfeitSide;

        /** 判负原因 */
        public String reason;

        /** 单步最长响应耗时（毫秒） */
        public long maxReplyMs;

        /** 单步响应耗时总和（毫秒） */
        public long totalReplyMs;

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            sb.append("步数=").append(moves)
                    .append(" 胜者=").append(winner == 0 ? "平局" : (winner == BLACK ? "黑" : "白"))
                    .append(" 平均响应=").append(moves == 0 ? 0 : totalReplyMs / moves).append("ms")
                    .append(" 最长响应=").append(maxReplyMs).append("ms");
            if (forfeitSide != null) {
                sb.append(" 判负=").append(forfeitSide).append(" 原因=").append(reason);
            }
            return sb.toString();
        }
    }

    /**
     * 命令行入口，用于人工/运维冒烟：直接跑一局并打印结果。
     * 用法：{@code MatchOrchestrator <脚本A> <脚本B> [局数] [预算ms] [堆MB]}
     */
    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: MatchOrchestrator <脚本A> <脚本B> [局数=2] [预算ms=200] [堆MB=64]");
            return;
        }
        Path a = Paths.get(args[0]);
        Path b = Paths.get(args[1]);
        int games = args.length > 2 ? Integer.parseInt(args[2]) : 2;
        long budgetMs = args.length > 3 ? Long.parseLong(args[3]) : 200L;
        int heapMb = args.length > 4 ? Integer.parseInt(args[4]) : 64;

        int aWins = 0;
        int bWins = 0;
        int draws = 0;
        for (int i = 0; i < games; i++) {
            boolean aIsBlack = (i % 2 == 0);
            try (MatchOrchestrator m = new MatchOrchestrator(a, b, budgetMs, heapMb)) {
                Result r = m.play(aIsBlack);
                System.out.println("第 " + (i + 1) + " 局: " + r);
                if (r.winner == 0) {
                    draws++;
                } else if (r.winner == (aIsBlack ? BLACK : WHITE)) {
                    aWins++;
                } else {
                    bWins++;
                }
            }
        }
        System.out.println("汇总: A 胜 " + aWins + " / B 胜 " + bWins + " / 平 " + draws);
    }
}
