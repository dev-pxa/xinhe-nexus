package com.xinhe.nexus.management.service;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

@EnabledIfEnvironmentVariable(named = "XINHE_PHONE_TEST_REDIS_HOST", matches = ".+")
class FeishuBotClientTest {
    @Test
    void sharedTokensBatchEncodingAndOneRetryAfterExplicitRejection() throws Exception {
        var connection =
                new LettuceConnectionFactory(System.getenv("XINHE_PHONE_TEST_REDIS_HOST"), 6379);
        connection.afterPropertiesSet();
        var redis = new StringRedisTemplate(connection);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var tokenCalls = new AtomicInteger();
        var reject = new AtomicBoolean();
        var failRefresh = new AtomicBoolean();
        var sent = new CopyOnWriteArrayList<JsonNode>();
        var headers = new CopyOnWriteArrayList<String>();
        var paths = new CopyOnWriteArrayList<String>();
        var json = new ObjectMapper();
        server.createContext(
                "/",
                ex -> {
                    String response;
                    if (ex.getRequestURI().getPath().equals("/token")) {
                        int n = tokenCalls.incrementAndGet();
                        response =
                                failRefresh.get()
                                        ? "{\"code\":123}"
                                        : "{\"code\":0,\"access_token\":\"t-"
                                                + n
                                                + "\",\"expires_in\":7200}";
                    } else {
                        paths.add(ex.getRequestURI().toString());
                        sent.add(json.readTree(ex.getRequestBody()));
                        headers.add(ex.getRequestHeaders().getFirst("Authorization"));
                        response =
                                reject.getAndSet(false)
                                        ? "{\"code\":99991663}"
                                        : ex.getRequestURI().getPath().contains("batch_send")
                                                ? "{\"code\":0,\"data\":{\"invalid_user_ids\":[\"b\"]}}"
                                                : "{\"code\":0,\"data\":{\"message_id\":\"test-message\"}}";
                    }
                    byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, bytes.length);
                    ex.getResponseBody().write(bytes);
                    ex.close();
                });
        server.start();
        var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        String app = UUID.randomUUID().toString();
        String key = "xinhe:feishu:bot:test:" + app;
        var client =
                new FeishuBotClient(
                        redis, json, app, "test", "test", origin.resolve("/token"), origin);
        var pool = Executors.newFixedThreadPool(4);
        try {
            var card = Map.of("schema", "2.0");
            var work = new ArrayList<Future<?>>();
            for (int i = 0; i < 4; i++)
                work.add(
                        pool.submit(
                                () -> client.send("ref", "user_id", List.of("a"), card, "uuid")));
            for (var future : work) future.get(15, TimeUnit.SECONDS);
            assertEquals(1, tokenCalls.get());
            assertEquals(4, sent.size());
            assertEquals("/open-apis/im/v1/messages?receive_id_type=user_id", paths.getLast());
            assertEquals("a", sent.getFirst().path("receive_id").asString());
            assertEquals(
                    "2.0",
                    json.readTree(sent.getFirst().path("content").asString())
                            .path("schema")
                            .asString());
            assertEquals(
                    Set.of("b"), client.send("ref", "user_id", List.of("a", "b"), card, "unused"));
            assertEquals(2, sent.getLast().path("user_ids").size());
            assertEquals("/open-apis/message/v4/batch_send/", paths.getLast());
            assertTrue(sent.getLast().path("card").isObject());
            assertEquals(1, tokenCalls.get());
            redis.expire(key, Duration.ofSeconds(240));
            failRefresh.set(true);
            client.send("ref", "user_id", List.of("a"), card, "reuse");
            assertEquals("Bearer t-1", headers.getLast());
            failRefresh.set(false);
            client.send("ref", "user_id", List.of("a"), card, "refresh");
            assertEquals("Bearer t-3", headers.getLast());
            reject.set(true);
            client.send("ref", "user_id", List.of("a"), card, "same-id");
            assertEquals(4, tokenCalls.get());
            assertEquals("Bearer t-4", headers.getLast());
            assertEquals(sent.getLast(), sent.get(sent.size() - 2));
        } finally {
            pool.shutdownNow();
            server.stop(0);
            redis.delete(key);
            connection.destroy();
        }
    }
}
