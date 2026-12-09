package com.homepage.aibattle.controller;

import com.homepage.aibattle.ScriptStore;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * AI 对战脚本上传接口。
 *
 * <p>走 HTTP 而不是 WebSocket：文件传输、大小校验、错误提示都更自然，
 * WebSocket 只负责对局过程。上传成功后客户端拿到 scriptId，
 * 再通过 WS 的 select_script 消息引用它。
 *
 * <p>/api/** 受 SecurityConfig 保护，必须登录。
 */
@RestController
@RequestMapping("/api/aibattle")
public class AiBattleController {

    /** multipart 里允许的最大字节数，留一点余量给 UTF-8 中文 */
    private static final int MAX_BYTES = ScriptStore.MAX_SOURCE_LENGTH * 4;

    private final ScriptStore scriptStore;

    public AiBattleController(ScriptStore scriptStore) {
        this.scriptStore = scriptStore;
    }

    /** 上传 Lua 脚本，返回可供 WS 引用的标识 */
    @PostMapping("/scripts")
    public ResponseEntity<Map<String, Object>> upload(
            Authentication auth,
            @RequestParam("file") MultipartFile file) {

        Long userId = currentUserId(auth);
        if (userId == null) {
            return ResponseEntity.status(401).body(fail("未登录"));
        }
        if (file == null || file.isEmpty()) {
            return ResponseEntity.badRequest().body(fail("请选择要上传的 .lua 脚本"));
        }
        if (file.getSize() > MAX_BYTES) {
            return ResponseEntity.badRequest().body(fail("脚本文件过大"));
        }

        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            return ResponseEntity.badRequest().body(fail("读取文件失败"));
        }
        // 二进制内容一律拒绝：LuaJ 能直接加载字节码，那等于绕过源码检查
        for (byte b : bytes) {
            if (b == 0) {
                return ResponseEntity.badRequest().body(fail("不接受二进制文件，请上传 .lua 源码"));
            }
        }

        String source = new String(bytes, StandardCharsets.UTF_8);
        try {
            String id = scriptStore.put(userId, file.getOriginalFilename(), source);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("scriptId", id);
            body.put("filename", file.getOriginalFilename());
            body.put("length", source.length());
            return ResponseEntity.ok(body);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(fail(e.getMessage()));
        }
    }

    private static Map<String, Object> fail(String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("message", message);
        return body;
    }

    private Long currentUserId(Authentication auth) {
        if (auth == null || !(auth.getPrincipal() instanceof Long)) {
            return null;
        }
        return (Long) auth.getPrincipal();
    }
}
