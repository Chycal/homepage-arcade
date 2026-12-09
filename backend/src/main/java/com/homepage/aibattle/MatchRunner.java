package com.homepage.aibattle;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import org.luaj.vm2.Globals;

/**
 * 子进程入口：只负责「一个玩家脚本 + 一次通信」。
 *
 * <p>为什么必须是独立进程：语言层沙箱能挡住越权访问，但挡不住资源耗尽
 * （单个内置函数就能吃掉整个堆）。把脚本关进 {code -Xmx} 受限的 JVM，
 * 失控时死的是这个进程，不是主站。所以本类永远由
 * {@link MatchOrchestrator} 以子进程方式启动，不要在主应用里直接调用。
 *
 * <p>行协议（UTF-8，每行一条消息，父进程 stdout / 子进程 stdin）：
 * <pre>
 * 子 -> 父: READY                 启动成功
 *           FATAL &lt;原因&gt;          脚本加载失败
 * 父 -> 子: TURN &lt;me&gt; &lt;turn&gt; &lt;lastRow&gt; &lt;lastCol&gt; &lt;board225&gt;
 * 子 -> 父: MOVE &lt;row&gt; &lt;col&gt;      1-based 坐标
 *           ERR &lt;原因&gt;            非法/超时/脚本报错
 * 父 -> 子: QUIT                  退出
 * </pre>
 * 棋盘以 225 个字符编码：'0' 空、'1' 黑、'2' 白，行优先。
 */
public final class MatchRunner {

    /** 启动成功 */
    public static final String READY = "READY";

    /** 启动失败前缀 */
    public static final String FATAL = "FATAL";

    /** 请求走一步 */
    public static final String TURN = "TURN";

    /** 返回着法 */
    public static final String MOVE = "MOVE";

    /** 返回错误 */
    public static final String ERR = "ERR";

    /** 脚本 log(...) 的输出，可出现在 MOVE/ERR 之前，条数不限但受沙箱上限约束 */
    public static final String LOG = "LOG";

    /** 要求退出 */
    public static final String QUIT = "QUIT";

    /** 棋盘编码长度 */
    public static final int BOARD_CHARS = Sandbox.SIZE * Sandbox.SIZE;

    private MatchRunner() {
    }

    public static void main(String[] args) {
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);

        if (args.length < 2) {
            out.println(FATAL + " 用法: MatchRunner <脚本路径> <单步预算毫秒>");
            return;
        }

        String source;
        long budgetMs;
        try {
            source = new String(Files.readAllBytes(Paths.get(args[0])), StandardCharsets.UTF_8);
            budgetMs = Long.parseLong(args[1]);
        } catch (IOException | RuntimeException e) {
            out.println(FATAL + " 读取脚本失败: " + e.getMessage());
            return;
        }

        List<String> logs = new ArrayList<>();
        Globals g = Sandbox.newGlobals(budgetMs * 1_000_000L, logs);
        try {
            Sandbox.loadScript(g, source, args[0]);
        } catch (RuntimeException e) {
            out.println(FATAL + " 脚本加载失败: " + e.getMessage());
            return;
        }
        out.println(READY);

        try {
            serve(g, out, logs);
        } catch (IOException e) {
            // 父进程关闭管道属于正常退出路径，不当作错误
        }
    }

    private static void serve(Globals g, PrintStream out, List<String> logs) throws IOException {
        BufferedReader in = new BufferedReader(
                new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith(QUIT)) {
                return;
            }
            if (!line.startsWith(TURN + " ")) {
                out.println(ERR + " 未知指令");
                continue;
            }
            handleTurn(g, out, logs, line);
        }
    }

    private static void handleTurn(Globals g, PrintStream out, List<String> logs, String line) {
        String[] f = line.split(" ");
        if (f.length < 6) {
            out.println(ERR + " TURN 参数不足");
            return;
        }
        int player;
        int turn;
        int lastRow;
        int lastCol;
        String encoded;
        try {
            player = Integer.parseInt(f[1]);
            turn = Integer.parseInt(f[2]);
            lastRow = Integer.parseInt(f[3]);
            lastCol = Integer.parseInt(f[4]);
            encoded = f[5];
        } catch (NumberFormatException e) {
            out.println(ERR + " TURN 参数非法");
            return;
        }
        if (encoded.length() != BOARD_CHARS) {
            out.println(ERR + " 棋盘编码长度应为 " + BOARD_CHARS);
            return;
        }

        int[][] board = new int[Sandbox.SIZE][Sandbox.SIZE];
        for (int i = 0; i < BOARD_CHARS; i++) {
            char ch = encoded.charAt(i);
            board[i / Sandbox.SIZE][i % Sandbox.SIZE] = ch - '0';
        }
        int[] last = (lastRow > 0 && lastCol > 0) ? new int[]{lastRow, lastCol} : null;

        // 第 7 段是棋谱（"r,c,p;r,c,p"），缺省或 "-" 表示空
        List<int[]> history = parseHistory(f.length > 6 ? f[6] : null);

        logs.clear();
        Sandbox.MoveResult r = Sandbox.ask(g, board, player, turn, last, history);

        // 日志先发，再发终结行；父进程读到 MOVE/ERR 才认为本步结束
        for (String logLine : logs) {
            out.println(LOG + " " + logLine);
        }
        if (r.isOk()) {
            out.println(MOVE + " " + r.row + " " + r.col);
        } else {
            out.println(ERR + " " + r.error);
        }
    }

    /** "5,5,1;6,6,2" -> List<int[]>；空或 "-" 返回空列表 */
    private static List<int[]> parseHistory(String encoded) {
        List<int[]> out = new ArrayList<>();
        if (encoded == null || encoded.isEmpty() || "-".equals(encoded)) {
            return out;
        }
        for (String item : encoded.split(";")) {
            String[] p = item.split(",");
            if (p.length != 3) {
                continue;
            }
            try {
                out.add(new int[]{Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2])});
            } catch (NumberFormatException ignored) {
                // 坏数据直接跳过，不影响本步
            }
        }
        return out;
    }

    /** 棋盘编码，供父进程使用 */
    public static String encode(int[][] board) {
        StringBuilder sb = new StringBuilder(BOARD_CHARS);
        for (int[] row : board) {
            for (int v : row) {
                sb.append((char) ('0' + v));
            }
        }
        return sb.toString();
    }
}
