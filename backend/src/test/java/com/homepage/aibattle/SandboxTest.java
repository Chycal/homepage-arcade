package com.homepage.aibattle;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.luaj.vm2.Globals;
import org.luaj.vm2.LuaError;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 受限 Lua 环境的安全边界测试。
 *
 * <p>这些断言是「玩家脚本碰不到宿主机」这条承诺的唯一证据，
 * 任何一条失守都意味着沙箱不成立，不能放宽。
 */
class SandboxTest {

    private static final long BUDGET_MS = 200L;

    private static Globals newGlobals() {
        return Sandbox.newGlobals(BUDGET_MS * 1_000_000L);
    }

    static String readResource(String path) throws IOException {
        try (InputStream in = SandboxTest.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IOException("资源不存在: " + path);
            }
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[8192];
            int n;
            while ((n = in.read(tmp)) > 0) {
                buf.write(tmp, 0, n);
            }
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    @Nested
    @DisplayName("越权访问")
    class Isolation {

        @Test
        @DisplayName("危险库与文件加载入口一律不可见")
        void dangerousGlobalsAreAbsent() {
            Globals g = newGlobals();
            String[] banned = {
                    "os", "io", "luajava", "debug", "package",
                    "dofile", "loadfile", "load", "loadstring", "require",
            };
            for (String name : banned) {
                assertThat(g.get(name).isnil()).as("全局 %s 应为 nil", name).isTrue();
            }
        }

        @Test
        @DisplayName("调用 os.execute 会被拒绝")
        void osExecuteIsRejected() {
            Globals g = newGlobals();
            assertThatThrownBy(() -> g.load("return os.execute('id')", "t").call())
                    .isInstanceOf(LuaError.class);
        }

        @Test
        @DisplayName("调用 dofile 读取文件会被拒绝")
        void dofileIsRejected() {
            Globals g = newGlobals();
            assertThatThrownBy(() -> g.load("return dofile('/etc/passwd')", "t").call())
                    .isInstanceOf(LuaError.class);
        }

        @Test
        @DisplayName("拒绝以 ESC 开头的二进制字节码块")
        void binaryChunkIsRejected() {
            Globals g = newGlobals();
            assertThatThrownBy(() -> Sandbox.loadScript(g, "\u001bLuaQ\u0001\u0004", "bin"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("字节码");
        }

        @Test
        @DisplayName("脚本必须定义 move(state)")
        void moveFunctionIsRequired() {
            Globals g = newGlobals();
            assertThatThrownBy(() -> Sandbox.loadScript(g, "local x = 1", "nomove"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("move");
        }
    }

    @Nested
    @DisplayName("资源限制")
    class ResourceLimits {

        @Test
        @DisplayName("纯 Lua 死循环在单步预算内被中断")
        void infiniteLoopIsInterrupted() {
            Globals g = newGlobals();
            Sandbox.loadScript(g, "function move(state) while true do end end", "loop");

            long t0 = System.nanoTime();
            Sandbox.MoveResult r = Sandbox.ask(g, new int[Sandbox.SIZE][Sandbox.SIZE], 1, 0, null);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

            assertThat(r.isOk()).isFalse();
            assertThat(r.error).contains(Sandbox.TIMEOUT_MESSAGE);
            assertThat(elapsedMs)
                    .as("应在预算附近中断，而不是无限执行")
                    .isLessThan(3_000L);
        }

        @Test
        @DisplayName("无限递归被拦下而不是打穿宿主栈")
        void infiniteRecursionIsStopped() {
            Globals g = newGlobals();
            Sandbox.loadScript(g,
                    "function move(state) local function f() return f() + 1 end return f() end",
                    "rec");

            Sandbox.MoveResult r = Sandbox.ask(g, new int[Sandbox.SIZE][Sandbox.SIZE], 1, 0, null);
            assertThat(r.isOk()).isFalse();
        }

        @Test
        @DisplayName("print 被摘除，脚本无法往 stdout 写东西干扰协议")
        void printIsRemoved() {
            Globals g = newGlobals();
            Sandbox.loadScript(g, "function move(state) return { row = 1, col = 1 } end", "p");
            assertThat(g.get("print").isnil()).isTrue();
        }
    }

    @Nested
    @DisplayName("着法校验")
    class MoveValidation {

        @Test
        @DisplayName("越界坐标被判非法")
        void outOfRangeIsRejected() {
            Globals g = newGlobals();
            Sandbox.loadScript(g, "function move(state) return { row = 0, col = 99 } end", "oob");
            Sandbox.MoveResult r = Sandbox.ask(g, new int[Sandbox.SIZE][Sandbox.SIZE], 1, 0, null);
            assertThat(r.isOk()).isFalse();
            assertThat(r.error).contains("越界");
        }

        @Test
        @DisplayName("落在已有棋子上被判非法")
        void occupiedIsRejected() {
            Globals g = newGlobals();
            Sandbox.loadScript(g, "function move(state) return { row = 8, col = 8 } end", "occ");
            int[][] board = new int[Sandbox.SIZE][Sandbox.SIZE];
            board[7][7] = 1;
            Sandbox.MoveResult r = Sandbox.ask(g, board, 2, 1, null);
            assertThat(r.isOk()).isFalse();
            assertThat(r.error).contains("已有棋子");
        }

        @Test
        @DisplayName("返回值不是表时被判非法")
        void nonTableReturnIsRejected() {
            Globals g = newGlobals();
            Sandbox.loadScript(g, "function move(state) return 'oops' end", "bad");
            Sandbox.MoveResult r = Sandbox.ask(g, new int[Sandbox.SIZE][Sandbox.SIZE], 1, 0, null);
            assertThat(r.isOk()).isFalse();
        }
    }

    @Nested
    @DisplayName("契约")
    class Contract {

        @Test
        @DisplayName("基准脚本在空盘上返回天元（1-based 8,8）")
        void baselineTakesCenter() throws IOException {
            Globals g = newGlobals();
            Sandbox.loadScript(g, readResource("aibattle/baseline-greedy.lua"), "baseline");
            Sandbox.MoveResult r = Sandbox.ask(g, new int[Sandbox.SIZE][Sandbox.SIZE], 1, 0, null);

            assertThat(r.isOk()).isTrue();
            assertThat(r.row).isEqualTo(8);
            assertThat(r.col).isEqualTo(8);
        }

        @Test
        @DisplayName("state.last 在第一手是 nil，不会误判成 {0,0}")
        void lastIsNilOnFirstMove() {
            Globals g = newGlobals();
            Sandbox.loadScript(g,
                    "function move(state) "
                            + "  if state.last == nil then return { row = 8, col = 8 } end "
                            + "  return { row = 1, col = 1 } end",
                    "last");

            Sandbox.MoveResult r = Sandbox.ask(g, new int[Sandbox.SIZE][Sandbox.SIZE], 1, 0, null);
            assertThat(r.isOk()).isTrue();
            assertThat(r.row).isEqualTo(8);
            assertThat(r.col).isEqualTo(8);
        }

        @Test
        @DisplayName("state.history 按顺序传给脚本")
        void historyIsPassed() {
            Globals g = newGlobals();
            Sandbox.loadScript(g,
                    "function move(state) "
                            + "  local first = state.history[1] "
                            + "  return { row = first.row, col = first.col + 1 } end",
                    "hist");

            int[][] board = new int[Sandbox.SIZE][Sandbox.SIZE];
            board[4][5] = 1;   // 历史第一手 (5,6)
            java.util.List<int[]> history = new java.util.ArrayList<>();
            history.add(new int[]{5, 6, 1});

            Sandbox.MoveResult r = Sandbox.ask(g, board, 2, 1, new int[]{5, 6}, history);
            assertThat(r.isOk()).isTrue();
            assertThat(r.row).isEqualTo(5);
            assertThat(r.col).isEqualTo(7);
        }

        @Test
        @DisplayName("log(...) 收集到内存里，不写 stdout")
        void logIsCollected() {
            java.util.List<String> logs = new java.util.ArrayList<>();
            Globals g = Sandbox.newGlobals(BUDGET_MS * 1_000_000L, logs);
            Sandbox.loadScript(g,
                    "function move(state) log('score', 42) return { row = 8, col = 8 } end", "log");

            Sandbox.MoveResult r = Sandbox.ask(g, new int[Sandbox.SIZE][Sandbox.SIZE], 1, 0, null);
            assertThat(r.isOk()).isTrue();
            assertThat(logs).containsExactly("score\t42");
        }

        @Test
        @DisplayName("log 条数受上限约束，刷屏不会撑爆通信协议")
        void logIsBounded() {
            java.util.List<String> logs = new java.util.ArrayList<>();
            Globals g = Sandbox.newGlobals(BUDGET_MS * 1_000_000L, logs);
            Sandbox.loadScript(g,
                    "function move(state) for i = 1, 500 do log(i) end "
                            + "return { row = 8, col = 8 } end",
                    "spam");

            Sandbox.ask(g, new int[Sandbox.SIZE][Sandbox.SIZE], 1, 0, null);
            assertThat(logs).hasSize(Sandbox.MAX_LOG_LINES);
        }

        @Test
        @DisplayName("state 里的棋盘是 1-based，且能读到自己与对手的棋子")
        void boardIsOneBased() {
            Globals g = newGlobals();
            Sandbox.loadScript(g,
                    "function move(state) return { row = 1, col = 1 + (state.board[8][8] or 0) } end",
                    "probe");
            int[][] board = new int[Sandbox.SIZE][Sandbox.SIZE];
            board[7][7] = 1;   // 黑在 (8,8)（1-based）

            Sandbox.MoveResult r = Sandbox.ask(g, board, 2, 1, new int[]{8, 8});
            assertThat(r.isOk()).isTrue();
            assertThat(r.row).isEqualTo(1);
            assertThat(r.col).isEqualTo(2);
        }
    }
}
