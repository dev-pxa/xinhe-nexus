package com.xinhe.nexus.management.ai;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.ManagementException;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

import tools.jackson.databind.ObjectMapper;

import java.util.*;

/** Stateless MCP over Streamable HTTP. Every POST passes through ManagementAuthFilter. */
@RestController
class McpEndpoint {
    static final String VERSION = "2025-06-18";
    private final BusinessTools tools;
    private final ObjectMapper json;
    private final Conversations chat;

    McpEndpoint(BusinessTools tools, ObjectMapper json, Conversations chat) {
        this.tools = tools;
        this.json = json;
        this.chat = chat;
    }

    record Rpc(String jsonrpc, Object id, String method, Map<String, Object> params) {}

    @PostMapping(value = "/api/ai/mcp", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> rpc(
            @RequestBody Rpc rpc,
            @RequestAttribute("currentUser") ManagementUser user,
            @RequestAttribute(value = "mcpScope", required = false) String scope,
            @RequestAttribute(value = "mcpTask", required = false) String task,
            @RequestHeader(value = "Origin", required = false) String origin) {
        // The chat client is server-side. Refuse browser-originated credentialed MCP calls.
        if (origin != null) return ResponseEntity.status(403).build();
        if (!"2.0".equals(rpc.jsonrpc()) || rpc.method() == null)
            return error(rpc.id(), -32600, "无效请求");
        String requested =
                "tools/call".equals(rpc.method()) && rpc.params() != null
                        ? Objects.toString(rpc.params().get("name"), "")
                        : rpc.method();
        if (scope != null && !scope.equals(requested)) return ResponseEntity.status(403).build();
        if (rpc.id() == null) return ResponseEntity.accepted().build();
        try {
            Object result =
                    switch (rpc.method()) {
                        case "initialize" ->
                                Map.of(
                                        "protocolVersion",
                                        VERSION,
                                        "capabilities",
                                        Map.of("tools", Map.of()),
                                        "serverInfo",
                                        Map.of("name", "xinhe-management", "version", "1"));
                        case "ping" -> Map.of();
                        case "tools/list" -> Map.of("tools", tools.definitions(user));
                        case "tools/call" -> {
                            var params = Objects.requireNonNull(rpc.params());
                            if ("submit_action".equals(requested)) {
                                var input = json.valueToTree(params.get("arguments"));
                                if (scope == null || !task.equals(input.path("task").asString()))
                                    throw new ManagementException(HttpStatus.FORBIDDEN, "操作授权不匹配");
                                try {
                                    var receipt =
                                            chat.action(
                                                    user,
                                                    task,
                                                    json.treeToValue(
                                                            input.path("input"),
                                                            Conversations.Submit.class));
                                    yield Map.of(
                                            "content",
                                            List.of(Map.of("type", "text", "text", "操作已处理")),
                                            "structuredContent",
                                            receipt);
                                } catch (IllegalArgumentException ex) {
                                    throw new ManagementException(
                                            HttpStatus.CONFLICT, "操作信息已变化或不完整，请刷新后重新核对。");
                                }
                            }
                            var args = new LinkedHashMap<String, String>();
                            if (!(params.getOrDefault("arguments", Map.of())
                                    instanceof Map<?, ?> raw)) throw new IllegalArgumentException();
                            raw.forEach(
                                    (k, v) -> {
                                        if (!(k instanceof String key)
                                                || !(v instanceof String value))
                                            throw new IllegalArgumentException("字段必须为文本");
                                        args.put(key, value);
                                    });
                            try {
                                var continuing = args.remove("_continueSelection");
                                var reply =
                                        "true".equals(continuing) && scope != null
                                                ? chat.continueSelection(
                                                        user, task, requested, args)
                                                : tools.prepare(
                                                        user,
                                                        Objects.toString(params.get("name"), ""),
                                                        args);
                                yield Map.of(
                                        "content",
                                        List.of(
                                                Map.of(
                                                        "type",
                                                        "text",
                                                        "text",
                                                        json.writeValueAsString(reply.blocks()))),
                                        "structuredContent",
                                        reply,
                                        "isError",
                                        false);
                            } catch (ManagementException | IllegalArgumentException ex) {
                                yield Map.of(
                                        "content",
                                        List.of(
                                                Map.of(
                                                        "type",
                                                        "text",
                                                        "text",
                                                        Objects.toString(
                                                                ex.getMessage(), "业务参数无效"))),
                                        "isError",
                                        true);
                            }
                        }
                        default -> null;
                    };
            return result == null
                    ? error(rpc.id(), -32601, "未知方法")
                    : ResponseEntity.ok(Map.of("jsonrpc", "2.0", "id", rpc.id(), "result", result));
        } catch (IllegalArgumentException | NullPointerException e) {
            return error(rpc.id(), -32602, "工具参数无效");
        }
    }

    private ResponseEntity<?> error(Object id, int code, String message) {
        var reply = new LinkedHashMap<String, Object>();
        reply.put("jsonrpc", "2.0");
        reply.put("id", id);
        reply.put("error", Map.of("code", code, "message", message));
        return ResponseEntity.ok(reply);
    }
}
