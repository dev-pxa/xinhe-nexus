package com.xinhe.nexus.management.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import tools.jackson.databind.*;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

@Component
class FeishuBotClient {
    private static final Logger log = LoggerFactory.getLogger(FeishuBotClient.class);
    private static final DefaultRedisScript<Long> DELETE_MATCH =
            new DefaultRedisScript<>(
                    "if redis.call('GET', KEYS[1])==ARGV[1] then return redis.call('DEL', KEYS[1])"
                            + " end return 0",
                    Long.class);
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final String app, secret, cache;
    private final URI tokenUrl, apiOrigin;

    @Autowired
    FeishuBotClient(
            StringRedisTemplate redis,
            ObjectMapper json,
            @Value("${feishu.app.id:}") String app,
            @Value("${feishu.app.secret:}") String secret,
            @Value("${feishu.tenant.key:}") String tenant) {
        this(
                redis,
                json,
                app,
                secret,
                tenant,
                URI.create("https://accounts.feishu.cn/oauth/v3/token"),
                URI.create("https://open.feishu.cn"));
    }

    FeishuBotClient(
            StringRedisTemplate redis,
            ObjectMapper json,
            String app,
            String secret,
            String tenant,
            URI tokenUrl,
            URI apiOrigin) {
        this.redis = redis;
        this.json = json;
        this.app = app;
        this.secret = secret;
        this.tokenUrl = tokenUrl;
        this.apiOrigin = apiOrigin;
        this.cache = "xinhe:feishu:bot:" + tenant + ":" + app;
    }

    private record Reply(int status, JsonNode body, String trace) {}

    static class Unconfirmed extends IllegalStateException {
        Unconfirmed(String reason) {
            super(reason);
        }
    }

    private Reply post(URI uri, Object body, String token) {
        var request =
                HttpRequest.newBuilder(uri)
                        .timeout(Duration.ofSeconds(8))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if (token != null) request.header("Authorization", "Bearer " + token);
        try {
            var res = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Reply(
                    res.statusCode(),
                    json.readTree(res.body()),
                    res.headers().firstValue("X-Tt-Logid").orElse(""));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unconfirmed("飞书请求被中断");
        } catch (java.io.IOException | tools.jackson.core.JacksonException e) {
            throw new Unconfirmed("飞书连接失败或响应无效");
        }
    }

    private static void check(Reply reply) {
        if (reply.status() / 100 != 2
                || reply.body() == null
                || reply.body().path("code").asInt(-1) != 0)
            throw new IllegalStateException(
                    "飞书请求失败 HTTP="
                            + reply.status()
                            + " code="
                            + (reply.body() == null ? -1 : reply.body().path("code").asInt(-1))
                            + " log_id="
                            + reply.trace());
    }

    private String token() {
        String lock = cache + ":refresh", owner = UUID.randomUUID().toString();
        for (int i = 0; i < 110; i++) {
            String old = redis.opsForValue().get(cache);
            Long ttl = redis.getExpire(cache);
            if (old != null && ttl != null && ttl > 300) return old;
            if (Boolean.TRUE.equals(
                    redis.opsForValue().setIfAbsent(lock, owner, Duration.ofSeconds(12)))) {
                try {
                    String shared = redis.opsForValue().get(cache);
                    Long remaining = redis.getExpire(cache);
                    if (shared != null && remaining != null && remaining > 300) return shared;
                    var r =
                            post(
                                    tokenUrl,
                                    Map.of(
                                            "grant_type",
                                            "client_credentials",
                                            "client_id",
                                            app,
                                            "client_secret",
                                            secret),
                                    null);
                    check(r);
                    String token = r.body().path("access_token").asString("");
                    int seconds = r.body().path("expires_in").asInt(0);
                    if (token.isBlank() || seconds <= 0)
                        throw new IllegalStateException("飞书未返回有效凭证");
                    redis.opsForValue().set(cache, token, Duration.ofSeconds(seconds));
                    return token;
                } catch (RuntimeException e) {
                    Long remaining = redis.getExpire(cache);
                    if (old != null
                            && remaining != null
                            && remaining > 10
                            && old.equals(redis.opsForValue().get(cache))) {
                        log.warn("feishu_token_refresh_failed: {}", e.getMessage());
                        return old;
                    }
                    throw e;
                } finally {
                    redis.execute(DELETE_MATCH, List.of(lock), owner);
                }
            }
            if (old != null && ttl != null && ttl > 10) return old;
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("等待飞书凭证被中断");
            }
        }
        throw new IllegalStateException("取得飞书凭证超时");
    }

    private String sendToken() {
        try {
            return token();
        } catch (Unconfirmed failure) {
            throw new IllegalStateException("飞书凭证请求失败", failure);
        }
    }

    Set<String> send(String ref, String idType, List<String> ids, Object card, String uuid) {
        boolean batch = ids.size() > 1;
        String path =
                batch
                        ? "/open-apis/message/v4/batch_send/"
                        : "/open-apis/im/v1/messages?receive_id_type=" + idType;
        Object body =
                batch
                        ? Map.of(idType + "s", ids, "msg_type", "interactive", "card", card)
                        : Map.of(
                                "receive_id",
                                ids.getFirst(),
                                "msg_type",
                                "interactive",
                                "content",
                                json.writeValueAsString(card),
                                "uuid",
                                uuid);
        String token = sendToken();
        var reply = post(apiOrigin.resolve(path), body, token);
        // Retry only when Feishu explicitly rejected the credential before accepting the message.
        if (reply.body() != null
                && Set.of(99991663, 99991668, 99991671)
                        .contains(reply.body().path("code").asInt(-1))) {
            redis.execute(DELETE_MATCH, List.of(cache), token);
            reply = post(apiOrigin.resolve(path), body, sendToken());
        }
        if (reply.status() >= 500 || reply.body() == null || !reply.body().has("code"))
            throw new Unconfirmed("飞书发送结果未知 log_id=" + reply.trace());
        check(reply);
        var data = reply.body().path("data");
        var invalid = data.path("invalid_" + idType + "s");
        if (invalid.isArray() && invalid.size() > 0)
            log.warn(
                    "feishu_invalid_recipients ref={} ids={} log_id={}",
                    ref,
                    invalid,
                    reply.trace());
        log.info(
                "feishu_approval_accepted ref={} count={} message_id={} log_id={}",
                ref,
                ids.size(),
                data.path("message_id").asString(""),
                reply.trace());
        Set<String> rejected = new HashSet<>();
        for (var item : invalid) rejected.add(item.asString());
        return rejected;
    }
}
