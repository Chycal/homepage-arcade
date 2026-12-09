package com.homepage.aibattle;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 脚本上传校验：体积、二进制、语法、归属、配额。
 *
 * <p>这里只做「能不能收」的判断，不执行任何玩家代码——
 * 编译是安全的解析过程，执行必须留到隔离子进程里。
 */
class ScriptStoreTest {

    private ScriptStore store;

    @BeforeEach
    void setUp() {
        store = new ScriptStore();
    }

    private static final String VALID =
            "function move(state) return { row = 8, col = 8 } end";

    @Test
    @DisplayName("正常脚本可以保存并按 ID 取回")
    void storesAndFinds() {
        String id = store.put(1L, "my-ai.lua", VALID);
        ScriptStore.Script s = store.find(1L, id);

        assertThat(s).isNotNull();
        assertThat(s.source).isEqualTo(VALID);
        assertThat(s.filename).isEqualTo("my-ai.lua");
    }

    @Test
    @DisplayName("别人取不到我上传的脚本")
    void otherUserCannotRead() {
        String id = store.put(1L, "a.lua", VALID);

        assertThat(store.find(2L, id)).isNull();
        assertThat(store.find(null, id)).isNull();
    }

    @Test
    @DisplayName("空内容被拒绝")
    void rejectsEmpty() {
        assertThatThrownBy(() -> store.put(1L, "a.lua", "   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("空");
    }

    @Test
    @DisplayName("超过上限被拒绝")
    void rejectsTooLarge() {
        StringBuilder sb = new StringBuilder("-- ");
        while (sb.length() <= ScriptStore.MAX_SOURCE_LENGTH + 10) {
            sb.append('x');
        }
        assertThatThrownBy(() -> store.put(1L, "big.lua", sb.toString()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("过大");
    }

    @Test
    @DisplayName("二进制字节码块被拒绝")
    void rejectsBinaryChunk() {
        assertThatThrownBy(() -> store.put(1L, "x.lua", "\u001bLuaQ\u0001"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("字节码");
    }

    @Test
    @DisplayName("语法错误的脚本被拒绝，并且提示是语法问题")
    void rejectsSyntaxError() {
        assertThatThrownBy(() -> store.put(1L, "bad.lua", "function move(state) this is not lua end"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("语法");
    }

    @Test
    @DisplayName("同一用户超出配额时淘汰最早的一份")
    void evictsOldestForSameUser() throws Exception {
        for (int i = 0; i < 8; i++) {
            store.put(1L, "s" + i + ".lua", VALID);
            Thread.sleep(2);
        }
        // 每人最多保留 5 份，全站上限 50，这里受前者约束
        assertThat(store.size()).isLessThanOrEqualTo(5);
    }

    @Test
    @DisplayName("文件名中的路径与换行被清理")
    void sanitizesFilename() {
        String id = store.put(1L, "../../etc/pass\u001bwd.lua", VALID);
        assertThat(store.find(1L, id).filename).doesNotContain("/").doesNotContain("\u001b");
    }
}
