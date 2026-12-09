package com.homepage.aibattle;

import org.luaj.vm2.Globals;
import org.luaj.vm2.LoadState;
import org.luaj.vm2.LuaClosure;
import org.luaj.vm2.LuaError;
import org.luaj.vm2.LuaFunction;
import org.luaj.vm2.LuaTable;
import org.luaj.vm2.LuaValue;
import org.luaj.vm2.Varargs;
import org.luaj.vm2.compiler.LuaC;
import org.luaj.vm2.lib.BaseLib;
import org.luaj.vm2.lib.DebugLib;
import org.luaj.vm2.lib.MathLib;
import org.luaj.vm2.lib.StringLib;
import org.luaj.vm2.lib.TableLib;
import org.luaj.vm2.lib.VarArgFunction;

import java.util.List;

/**
 * 受限 Lua 运行环境，供「AI 对战」执行玩家上传的五子棋脚本。
 *
 * <p>安全模型分两层，缺一不可：
 * <ol>
 *   <li><b>语言层（本类）</b>：只装载 BaseLib / TableLib / StringLib / MathLib，
 *       并显式抹掉 BaseLib 自带的文件与字节码加载入口。脚本拿不到
 *       os / io / luajava / debug / package，也就无法触碰宿主机。</li>
 *   <li><b>资源层（调用方）</b>：本类的指令计数钩子负责「单步超时」，
 *       但它在单个内置函数内部不会触发（例如 string.rep 一次性吃掉大量内存），
 *       所以必须由调用方把脚本跑在独立子进程里，配合 -Xmx 与超时强杀。
 *       本类不能替代子进程隔离。</li>
 * </ol>
 *
 * <p>绝不能改用 JsePlatform.standardGlobals()——它会装载 OsLib / IoLib /
 * LuajavaLib，等于把操作系统交给陌生人。
 */
public final class Sandbox {

    /** 棋盘边长 */
    public static final int SIZE = 15;

    /** 空点 */
    public static final int EMPTY = 0;

    /** 单步超时的统一文案；调用方据此区分「超时判负」与「脚本内部报错」 */
    public static final String TIMEOUT_MESSAGE = "timeout: 单步超出时限";

    /**
     * BaseLib 里必须摘掉的全局：dofile / loadfile 能读文件系统，
     * load / loadstring 能加载字节码（等于绕过源码检查），
     * require 会走包加载，collectgarbage 可被用来制造停顿。
     * print 一并摘掉，避免脚本刷 stdout 干扰子进程的通信协议。
     */
    private static final String[] BANNED_GLOBALS = {
            "dofile", "loadfile", "load", "loadstring",
            "require", "collectgarbage", "print",
    };

    private Sandbox() {
    }

    /**
     * 创建一个空白的受限环境。每个对局方各持一份，互相不可见。
     *
     * @param budgetNanos 单步执行的纳秒预算
     */
    public static Globals newGlobals(long budgetNanos) {
        return newGlobals(budgetNanos, null);
    }

    /**
     * @param logSink 脚本 {@code log(...)} 的输出收集处；为 null 时日志直接丢弃
     */
    public static Globals newGlobals(long budgetNanos, List<String> logSink) {
        Globals g = new Globals();

        // 标准库加载时都会执行 env.get("package").get("loaded").set(...) 登记自己。
        // 我们刻意不装载 PackageLib，所以先放一个只有 loaded 的最小桩，
        // 等所有库装完再摘掉——脚本最终看不到 package。
        LuaTable pkgStub = new LuaTable();
        pkgStub.set("loaded", new LuaTable());
        g.set("package", pkgStub);

        g.load(new BaseLib());
        g.load(new TableLib());
        g.load(new StringLib());
        g.load(new MathLib());

        g.set("package", LuaValue.NIL);

        for (String name : BANNED_GLOBALS) {
            g.set(name, LuaValue.NIL);
        }

        // 唯一允许的输出通道：print 被摘掉了，用受控的 log 代替。
        // 输出收集到内存里随对局回显，不会写到子进程 stdout 污染通信协议。
        g.set("log", new LogFunction(logSink));

        // 编译器与解释器都是 Java 侧内部组件，不会向脚本暴露任何东西。
        LuaC.install(g);       // 源码 -> 字节码；不装会报 "No compiler."
        LoadState.install(g);  // 更快的解释器实现（后装，覆盖 loader）

        // 只挂载钩子实例，不装载 DebugLib 表本身：脚本看不到 debug 库，
        // 但解释器执行每条指令时仍会回调它。
        g.debuglib = new DeadlineLib(budgetNanos);
        return g;
    }

    /**
     * 编译并执行脚本源码，要求其定义 {@code function move(state)}。
     *
     * <p>只接受文本块；调用方应已拒绝以 ESC（0x1B）开头的二进制字节码文件。
     */
    public static void loadScript(Globals g, String source, String chunkName) {
        if (source != null && !source.isEmpty() && source.charAt(0) == 0x1B) {
            throw new IllegalArgumentException("拒绝加载二进制字节码块");
        }
        // Globals.load() 只编译并返回闭包，不执行。必须显式 call()，
        // 否则脚本里的 function move(state) 不会注册到全局。
        ((DeadlineLib) g.debuglib).resetClock();
        LuaValue chunk = g.load(source, chunkName);
        chunk.call();

        if (!g.get("move").isfunction()) {
            throw new IllegalArgumentException("脚本必须定义 function move(state)");
        }
    }

    /** 单步允许的日志条数上限，防止脚本刷屏 */
    static final int MAX_LOG_LINES = 20;

    /** 单条日志的字符上限 */
    static final int MAX_LOG_CHARS = 200;

    public static MoveResult ask(Globals g, int[][] board, int player, int turn, int[] last) {
        return ask(g, board, player, turn, last, null);
    }

    /**
     * 让脚本走一步。
     *
     * @param board   当前棋盘，0 空 / 1 黑 / 2 白
     * @param player  本方执子
     * @param turn    已落子数
     * @param last    对手上一手（1-based），无则 null（脚本侧 state.last 为 nil）
     * @param history 完整棋谱，每项 {row, col, player}；可为 null
     * @return 总是返回非 null；合法时 row/col 为 1-based 坐标，否则带 error
     */
    public static MoveResult ask(Globals g, int[][] board, int player, int turn,
                                 int[] last, List<int[]> history) {
        ((DeadlineLib) g.debuglib).resetClock();

        LuaTable state = new LuaTable();
        state.set("board", toLuaBoard(board));
        state.set("me", player);
        state.set("turn", turn);
        if (last != null) {
            LuaTable lastT = new LuaTable();
            lastT.set("row", last[0]);
            lastT.set("col", last[1]);
            state.set("last", lastT);
        }
        if (history != null) {
            LuaTable hist = new LuaTable();
            int i = 1;
            for (int[] mv : history) {
                LuaTable item = new LuaTable();
                item.set("row", mv[0]);
                item.set("col", mv[1]);
                item.set("player", mv[2]);
                hist.set(i++, item);
            }
            state.set("history", hist);
        }

        LuaValue ret;
        try {
            Varargs args = g.get("move").invoke(state);
            ret = args.arg1();
        } catch (LuaError e) {
            return MoveResult.error(format(e));
        } catch (StackOverflowError e) {
            return MoveResult.error("脚本递归过深");
        } catch (RuntimeException e) {
            return MoveResult.error(format(e));
        }

        if (ret == null || !ret.istable()) {
            return MoveResult.error("move(state) 必须返回 { row = r, col = c }");
        }
        int row = ret.get("row").toint();
        int col = ret.get("col").toint();
        if (row < 1 || row > SIZE || col < 1 || col > SIZE) {
            return MoveResult.error("坐标越界: (" + row + "," + col + ")");
        }
        if (board[row - 1][col - 1] != EMPTY) {
            return MoveResult.error("目标点已有棋子: (" + row + "," + col + ")");
        }
        return MoveResult.ok(row, col);
    }

    private static String format(Throwable e) {
        String msg = e.getMessage();
        return msg == null || msg.isEmpty() ? e.getClass().getSimpleName() : msg;
    }

    /** int[15][15] -> 1-based 的 Lua 嵌套表，与 Lua 习惯保持一致 */
    private static LuaTable toLuaBoard(int[][] board) {
        LuaTable t = new LuaTable();
        for (int r = 0; r < SIZE; r++) {
            LuaTable rowT = new LuaTable();
            for (int c = 0; c < SIZE; c++) {
                rowT.set(c + 1, LuaValue.valueOf(board[r][c]));
            }
            t.set(r + 1, rowT);
        }
        return t;
    }

    /**
     * 受控的调试输出：{@code log("...")} 会把参数拼成一行收集起来，随对局回显给玩家。
     *
     * <p>print 被摘掉了（它会写子进程 stdout，污染与父进程的通信协议），
     * 所以给一个只往内存里写的替代。条数与长度都设上限，防止脚本刷屏。
     */
    static final class LogFunction extends VarArgFunction {

        private final List<String> sink;

        LogFunction(List<String> sink) {
            this.sink = sink;
        }

        @Override
        public Varargs invoke(Varargs args) {
            if (sink == null) {
                return LuaValue.NIL;
            }
            if (sink.size() >= MAX_LOG_LINES) {
                return LuaValue.NIL;
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 1; i <= args.narg(); i++) {
                if (i > 1) {
                    sb.append('\t');
                }
                sb.append(args.arg(i).tojstring());
            }
            String text = sb.toString().replace('\n', ' ').replace('\r', ' ');
            if (text.length() > MAX_LOG_CHARS) {
                text = text.substring(0, MAX_LOG_CHARS) + "…";
            }
            sink.add(text);
            return LuaValue.NIL;
        }
    }

    /** 一步的结果：成功带坐标，失败带原因 */
    public static final class MoveResult {

        /** 1-based 行，失败时为 0 */
        public final int row;

        /** 1-based 列，失败时为 0 */
        public final int col;

        /** 失败原因，成功时为 null */
        public final String error;

        private MoveResult(int row, int col, String error) {
            this.row = row;
            this.col = col;
            this.error = error;
        }

        static MoveResult ok(int row, int col) {
            return new MoveResult(row, col, null);
        }

        static MoveResult error(String message) {
            return new MoveResult(0, 0, message);
        }

        public boolean isOk() {
            return error == null;
        }

        public boolean isTimeout() {
            return error != null && error.contains(TIMEOUT_MESSAGE);
        }
    }

    /**
     * 指令计数钩子。每 256 条指令看一次墙钟，超预算就抛异常中断脚本。
     *
     * <p>刻意不调用父类任何方法：DebugLib 的 callstack 由它自己的 call()
     * 初始化，而我们只把实例挂到 globals.debuglib 上、绝不装载 debug 表，
     * 所以父类方法会因为 callstack 为 null 而 NPE。
     * 解释器仍会照常回调这些方法，因此这里全部接管为无操作。
     */
    static final class DeadlineLib extends DebugLib {

        private final long budgetNanos;
        private long startNanos;
        private int ticks;
        private long instructionEstimate;

        DeadlineLib(long budgetNanos) {
            this.budgetNanos = budgetNanos;
            this.startNanos = -1L;
        }

        void resetClock() {
            this.startNanos = -1L;
            this.ticks = 0;
        }

        /** 粗略的已执行指令数，用于观测钩子开销 */
        long instructionEstimate() {
            return instructionEstimate;
        }

        @Override
        public void onCall(LuaFunction f) {
            // 无操作
        }

        @Override
        public void onCall(LuaClosure f, Varargs v, LuaValue[] stack) {
            // 无操作
        }

        @Override
        public void onReturn() {
            // 无操作
        }

        @Override
        public void onInstruction(int pc, Varargs v, int top) {
            instructionEstimate++;
            if (++ticks >= 256) {
                ticks = 0;
                long now = System.nanoTime();
                if (startNanos < 0) {
                    startNanos = now;
                } else if (now - startNanos > budgetNanos) {
                    throw new LuaError(TIMEOUT_MESSAGE);
                }
            }
        }

        /**
         * 异常向外传播时，LuaJ 会调用 traceback() 拼错误消息。父类实现依赖
         * callstack，若不接管，我们抛的 LuaError 会被一个 NullPointerException
         * 顶掉——现象是「脚本确实被中断了，但拿不到中断原因」，判负归因就丢了。
         */
        @Override
        public String traceback(int level) {
            return TIMEOUT_MESSAGE;
        }
    }
}
