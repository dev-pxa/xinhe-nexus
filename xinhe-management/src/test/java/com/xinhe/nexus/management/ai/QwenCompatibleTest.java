package com.xinhe.nexus.management.ai;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.HttpServer;
import com.xinhe.nexus.management.auth.ManagementUser;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import tools.jackson.databind.*;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

class QwenCompatibleTest {
    @Test
    void compatiblePingUsesChatCompletionsAndConsumesToolResult() throws Exception {
        var json = new ObjectMapper();
        var requests = new CopyOnWriteArrayList<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/compatible-mode/v1/chat/completions",
                e -> {
                    try (e) {
                        var request = json.readTree(e.getRequestBody().readAllBytes());
                        requests.add(request);
                        var reply =
                                requests.size() == 1
                                        ? """
{"role":"assistant","content":null,"tool_calls":[{"id":"ping-1","type":"function","function":{"name":"connection_ping","arguments":"{}"}}]}
"""
                                        : """
                                        {"role":"assistant","content":"连接成功"}
                                        """;
                        String body =
                                """
{"usage":{"prompt_tokens":10000,"completion_tokens":1000,"total_tokens":11000,"prompt_tokens_details":{"cached_tokens":6000}},"id":"chatcmpl-test","object":"chat.completion","created":1,"model":"qwen3.8-flash","choices":[{"index":0,"message":%s,"finish_reason":"%s"}]}
"""
                                        .formatted(
                                                reply,
                                                requests.size() == 1 ? "tool_calls" : "stop");
                        byte[] data = body.getBytes(StandardCharsets.UTF_8);
                        e.getResponseHeaders().set("Content-Type", "application/json");
                        e.sendResponseHeaders(200, data.length);
                        e.getResponseBody().write(data);
                    }
                });
        server.start();
        try {
            var db = mock(JdbcTemplate.class);
            var agent = new QwenAgent(json, null, new UsageMeter(db, json));
            var profile =
                    new ModelProfiles.Profile(
                            "fixture",
                            "阿里云百炼",
                            "http://127.0.0.1:"
                                    + server.getAddress().getPort()
                                    + "/compatible-mode/v1",
                            "qwen3.8-flash",
                            1,
                            new BigDecimal("0.8"),
                            new BigDecimal("2.7"),
                            new BigDecimal("0.1"),
                            true);
            agent.test(
                    new ModelProfiles.Resolved(profile, "test-only", false),
                    new ManagementUser(
                            1,
                            null,
                            null,
                            "root",
                            "平台管理员",
                            List.of("PLATFORM_ADMIN"),
                            List.of(),
                            false,
                            1));
            var inserts =
                    mockingDetails(db).getInvocations().stream()
                            .filter(x -> x.getMethod().getName().equals("update"))
                            .toList();
            assertEquals(2, inserts.size());
            for (var insert : inserts) {
                var params = insert.getArguments();
                assertEquals(6000L, params[22], java.util.Arrays.toString(params));
                assertEquals(0, new BigDecimal("0.0065").compareTo((BigDecimal) params[23]));
            }
            assertEquals(2, requests.size());
            var first = requests.getFirst();
            assertEquals("qwen3.8-flash", first.path("model").asString());
            assertTrue(first.path("enable_thinking").isBoolean());
            assertFalse(first.path("enable_thinking").asBoolean());
            assertTrue(first.path("tools").toString().contains("connection_ping"));
            assertTrue(requests.getLast().path("messages").toString().contains("连接成功"));
        } finally {
            server.stop(0);
        }
    }
}
