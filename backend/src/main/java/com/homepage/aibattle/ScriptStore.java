package com.homepage.aibattle;

import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 已上传脚本的内存存储。
 *
 * <p>为什么放内存而不是落库：脚本只在「准备到开局」这段短时间内被引用，
 * 对局结束即失效，没有留存价值（本版本也没有战绩/回放）。放内存省掉了
 * 建表、清理任务和磁盘权限问题——尤其是降权之后子进程要读脚本文件的场景，
 * 少一个可写目录就少一个隐患。
 *
 * <p>上传时做三道校验：体积上限、拒绝二进制字节码块、能编译通过。
 * 注意这里<b>只编译不执行</b>：编译是安全的解析过程，执行则会真的跑玩家的代码，
 * 那必须留到隔离子进程里做。
 */
@Component
public class ScriptStore {

    /** 单份脚本上限（字符数）。Lua 源码里中文按字符计，64KB 已远超正常 AI 所需 */
    public static final int MAX_SOURCE_LENGTH = 64 * 1024;

    /** 每个用户最多同时保留的脚本数 */
    private static final int MAX_PER_USER = 5;

    /** 全站最多保留的脚本数 */
    private static final int MAX_TOTAL = 50;

    /** 未被使用的脚本保留时长 */
    private static final long TTL_MS = 30 * 60 * 1000L;

    private final Map<String, Script> scripts = new ConcurrentHashMap<>();

    /** 一份已上传的脚本 */
    public static final class Script {

        /** 脚本标识（UUID） */
        public final String id;

        /** 上传者用户 ID */
        public final Long userId;

        /** 原始文件名，仅用于展示 */
        public final String filename;

        /** Lua 源码 */
        public final String source;

        /** 上传时间戳 */
        public final long uploadedAt;

        Script(String id, Long userId, String filename, String source, long uploadedAt) {
            this.id = id;
            this.userId = userId;
            this.filename = filename;
            this.source = source;
            this.uploadedAt = uploadedAt;
        }

        public int length() {
            return source.length();
        }
    }

    /**
     * 校验并保存脚本。
     *
     * @return 新脚本的标识
     * @throws IllegalArgumentException 体积超限、是二进制块或编译不通过
     */
    public String put(Long userId, String filename, String source) {
        if (userId == null) {
            throw new IllegalArgumentException("未登录");
        }
        if (source == null || source.trim().isEmpty()) {
            throw new IllegalArgumentException("脚本内容为空");
        }
        if (source.length() > MAX_SOURCE_LENGTH) {
            throw new IllegalArgumentException("脚本过大，上限 " + MAX_SOURCE_LENGTH + " 字符");
        }
        if (source.charAt(0) == 0x1B) {
            throw new IllegalArgumentException("不接受二进制字节码，请上传 .lua 源码");
        }
        checkCompiles(source);

        evictExpired();
        evictIfNeeded(userId);

        String id = UUID.randomUUID().toString().replace("-", "");
        scripts.put(id, new Script(id, userId, safeName(filename), source, System.currentTimeMillis()));
        return id;
    }

    /** 按 ID 取脚本；只允许取自己上传的，取不到返回 null */
    public Script find(Long userId, String id) {
        if (userId == null || id == null) {
            return null;
        }
        Script s = scripts.get(id);
        if (s == null || !userId.equals(s.userId)) {
            return null;
        }
        return s;
    }

    /** 当前保存的脚本数（测试与运维观测用） */
    public int size() {
        return scripts.size();
    }

    /**
     * 只编译不执行。编译失败说明语法有问题，可以让玩家在上传阶段就看到错误；
     * 执行则会真的跑玩家代码，绝不能发生在主进程里。
     */
    private void checkCompiles(String source) {
        try {
            org.luaj.vm2.Globals g = Sandbox.newGlobals(1_000_000L);
            g.load(source, "upload");
        } catch (org.luaj.vm2.LuaError e) {
            throw new IllegalArgumentException("Lua 语法错误：" + e.getMessage());
        } catch (StackOverflowError e) {
            throw new IllegalArgumentException("脚本嵌套层级过深，无法编译");
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("脚本无法解析：" + e.getMessage());
        }
    }

    private void evictExpired() {
        long now = System.currentTimeMillis();
        scripts.values().removeIf(s -> now - s.uploadedAt > TTL_MS);
    }

    private void evictIfNeeded(Long userId) {
        long mine = scripts.values().stream().filter(s -> userId.equals(s.userId)).count();
        if (mine >= MAX_PER_USER) {
            scripts.values().stream()
                    .filter(s -> userId.equals(s.userId))
                    .min(Comparator.comparingLong(s -> s.uploadedAt))
                    .ifPresent(s -> scripts.remove(s.id));
        }
        if (scripts.size() >= MAX_TOTAL) {
            scripts.values().stream()
                    .min(Comparator.comparingLong(s -> s.uploadedAt))
                    .ifPresent(s -> scripts.remove(s.id));
        }
    }

    /** 文件名只用于展示，去掉路径与可疑字符并限长 */
    private static String safeName(String filename) {
        if (filename == null || filename.isBlank()) {
            return "script.lua";
        }
        String name = filename.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        name = name.replaceAll("[\\p{Cntrl}]", "").trim();
        if (name.isEmpty()) {
            return "script.lua";
        }
        return name.length() > 80 ? name.substring(0, 80) : name;
    }
}
