package com.homepage.aibattle;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 子进程隔离的端到端测试：真实 spawn 两个 JVM，跑完整对局。
 *
 * <p>这些用例要验证的是「失控脚本只死自己」，因此必须走真实进程，
 * 不能退化成同进程调用。堆上限刻意压低到 48MB，便于暴露内存问题，
 * 也让测试在 1.3GB 的小机器上跑得动。
 */
class MatchOrchestratorTest {

    private static final long BUDGET_MS = 200L;
    private static final int HEAP_MB = 48;

    private final List<Path> tempFiles = new ArrayList<>();

    @BeforeEach
    void setUp() {
        tempFiles.clear();
    }

    @AfterEach
    void tearDown() {
        for (Path p : tempFiles) {
            try {
                Files.deleteIfExists(p);
            } catch (IOException ignored) {
                // 临时文件清理失败不影响断言
            }
        }
    }

    private Path tempScript(String content) throws IOException {
        Path p = Files.createTempFile("aibattle-test-", ".lua");
        Files.write(p, content.getBytes(StandardCharsets.UTF_8));
        p.toFile().deleteOnExit();
        tempFiles.add(p);
        return p;
    }

    private Path baselineScript() throws IOException {
        return tempScript(SandboxTest.readResource("aibattle/baseline-greedy.lua"));
    }

    private Path randomScript() throws IOException {
        return tempScript(SandboxTest.readResource("aibattle/random-legal.lua"));
    }

    @Nested
    @DisplayName("正常对局")
    class NormalPlay {

        @Test
        @DisplayName("基准脚本执黑战胜随机脚本，全程无判负")
        void baselineBeatsRandom() throws Exception {
            try (MatchOrchestrator m = new MatchOrchestrator(
                    baselineScript(), randomScript(), BUDGET_MS, HEAP_MB)) {
                MatchOrchestrator.Result r = m.play(true);

                assertThat(r.finished).isTrue();
                assertThat(r.forfeitSide).as("不应有人判负").isNull();
                assertThat(r.winner).as("基准执黑应获胜").isEqualTo(MatchOrchestrator.BLACK);
                assertThat(r.moves).isGreaterThan(0);
            }
        }
    }

    @Nested
    @DisplayName("失控脚本")
    class RunawayScripts {

        @Test
        @DisplayName("死循环脚本被单步超时判负，对手不受影响")
        void infiniteLoopForfeits() throws Exception {
            Path looping = tempScript("function move(state) while true do end end");

            try (MatchOrchestrator m = new MatchOrchestrator(
                    looping, randomScript(), 100L, HEAP_MB)) {
                MatchOrchestrator.Result r = m.play(true);   // 死循环方执黑，第一手就炸

                assertThat(r.finished).isTrue();
                assertThat(r.forfeitSide).isEqualTo("A");
                assertThat(r.reason).contains("timeout");
                assertThat(r.winner).isEqualTo(MatchOrchestrator.WHITE);
            }
        }

        @Test
        @DisplayName("返回非法坐标的脚本被判负，而不是让对局继续")
        void illegalMoveForfeits() throws Exception {
            Path illegal = tempScript("function move(state) return { row = 99, col = 99 } end");

            try (MatchOrchestrator m = new MatchOrchestrator(
                    illegal, randomScript(), BUDGET_MS, HEAP_MB)) {
                MatchOrchestrator.Result r = m.play(true);

                assertThat(r.finished).isTrue();
                assertThat(r.forfeitSide).isEqualTo("A");
                assertThat(r.winner).isEqualTo(MatchOrchestrator.WHITE);
            }
        }

        @Test
        @DisplayName("脚本语法错误时子进程启动即失败并抛出，不污染对局")
        void brokenScriptFailsAtStartup() throws Exception {
            Path broken = tempScript("function move(state) this is not lua end");

            try {
                new MatchOrchestrator(broken, randomScript(), BUDGET_MS, HEAP_MB)
                        .close();
                org.assertj.core.api.Assertions.fail("应因脚本加载失败而抛异常");
            } catch (IllegalStateException e) {
                assertThat(e.getMessage()).contains("脚本启动失败");
            }
        }
    }
}
