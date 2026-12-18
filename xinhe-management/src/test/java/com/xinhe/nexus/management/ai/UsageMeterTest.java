package com.xinhe.nexus.management.ai;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.xinhe.nexus.management.auth.ManagementUser;

import okhttp3.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.List;

class UsageMeterTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ModelProfiles.Profile p =
            new ModelProfiles.Profile(
                    "test",
                    "test",
                    "https://example.com/v1",
                    "m",
                    1,
                    new BigDecimal("0.8"),
                    new BigDecimal("2.7"),
                    new BigDecimal("0.1"),
                    true);

    @Test
    void cachedPortionIsNotCountedTwice() {
        var v =
                UsageMeter.price(
                        p,
                        json.readTree(
                                """
{"prompt_tokens":10000,"completion_tokens":1000,"prompt_tokens_details":{"cached_tokens":6000}}
"""));
        assertEquals(6000L, v.cached());
        assertEquals(0, v.fee().compareTo(new BigDecimal("0.0065")));
        assertEquals(0, v.savings().compareTo(new BigDecimal("0.0042")));
        assertEquals(
                0,
                UsageMeter.price(
                                p,
                                json.readTree(
                                        """
{"input_tokens":10000,"output_tokens":1000,"cached_tokens":0}
"""))
                        .fee()
                        .compareTo(new BigDecimal("0.0107")));
    }

    @Test
    void unknownAndUnpriceableAreNeverFree() {
        assertNull(UsageMeter.price(p, null).fee());
        for (String cache :
                new String[] {
                    "",
                    ",\"cached_tokens\":-1",
                    ",\"cached_tokens\":101",
                    ",\"cached_tokens\":0,\"cache_creation_input_tokens\":1"
                }) {
            var v =
                    UsageMeter.price(
                            p,
                            json.readTree(
                                    "{\"input_tokens\":100,\"output_tokens\":10" + cache + "}"));
            assertEquals(100L, v.input());
            assertNull(v.fee());
        }
    }

    private UsageMeter.Turn turn(JdbcTemplate db) {
        return new UsageMeter(db, json)
                .new Turn(
                        p,
                        new ManagementUser(
                                1,
                                null,
                                null,
                                "admin",
                                "管理员",
                                List.of("PLATFORM_ADMIN"),
                                List.of(),
                                false,
                                1),
                        "run",
                        "task",
                        "PC",
                        "连接测试");
    }

    @Test
    void okhttpDeadlineIsMeteredAsTimeoutEvenBeforeExceptionWrapping() {
        var db = mock(JdbcTemplate.class);
        var turn = turn(db);
        var http = new OkHttpClient.Builder()
                .callTimeout(java.time.Duration.ofMillis(600))
                .addInterceptor(turn::intercept)
                .addInterceptor(chain -> {
                    // Do not contact a provider. Simulate the cancellation visible inside OkHttp.
                    long end = System.nanoTime() + java.time.Duration.ofSeconds(3).toNanos();
                    while (!chain.call().isCanceled() && System.nanoTime() < end)
                        java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
                    throw new java.io.IOException("Canceled");
                })
                .build();
        var req = new Request.Builder().url("http://127.0.0.1/").build();
        assertThrows(java.io.InterruptedIOException.class, () -> http.newCall(req).execute());
        var writes = mockingDetails(db).getInvocations().stream()
                .filter(x -> x.getMethod().getName().equals("update"))
                .map(x -> x.getArguments()[26])
                .toList();
        assertEquals(List.of("超时"), writes);
        assertTrue(turn.lastRequestTimedOut);
    }

    @Test
    void distinguishTransportTimeoutFromInterruption() {
        assertEquals(java.time.Duration.ofSeconds(120), QwenAgent.MODEL_TIMEOUT);
        assertTrue(UsageMeter.timedOut(new java.net.SocketTimeoutException()));
        assertTrue(UsageMeter.timedOut(new java.net.http.HttpTimeoutException("slow")));
        assertTrue(UsageMeter.timedOut(new java.util.concurrent.CompletionException(
                new java.io.InterruptedIOException("timeout"))));
        assertFalse(UsageMeter.timedOut(new java.io.InterruptedIOException("interrupted")));
        assertFalse(UsageMeter.timedOut(new java.io.IOException("Canceled")));
    }

    @Test
    void streamCountsOnlyFinalTotalsOnceAndLabelsRetry() throws Exception {
        var db = mock(JdbcTemplate.class);
        var turn = turn(db);
        var req = new Request.Builder().url("https://example.com/v1").build();
        var chain = mock(Interceptor.Chain.class);
        when(chain.request()).thenReturn(req);
        var builder =
                new Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("test");
        String stream =
                """
data: {"usage":{"input_tokens":64,"output_tokens":1,"cached_tokens":0}}

data: {"usage":null}
data: {"usage":{"input_tokens":64,"output_tokens":16,"cached_tokens":20}}
data: [DONE]
""";
        when(chain.proceed(req))
                .thenReturn(
                        builder.code(429)
                                .body(ResponseBody.create("{}", MediaType.get("application/json")))
                                .build(),
                        builder.code(200)
                                .header("Content-Type", "text/event-stream")
                                .body(
                                        ResponseBody.create(
                                                stream, MediaType.get("text/event-stream")))
                                .build());
        try (var error = turn.intercept(chain)) {
            assertEquals("{}", error.body().string());
        }
        try (var success = turn.intercept(chain)) {
            assertEquals(stream, success.body().string());
        }
        var writes =
                mockingDetails(db).getInvocations().stream()
                        .filter(x -> x.getMethod().getName().equals("update"))
                        .map(x -> x.getArguments())
                        .toList();
        assertEquals(2, writes.size());
        assertEquals("限流", writes.getFirst()[26]);
        assertNull(writes.getFirst()[23]);
        var last = writes.getLast();
        assertEquals(64L, last[20]);
        assertEquals(16L, last[21]);
        assertEquals(20L, last[22]);
        assertEquals("成功", last[26]);
        assertEquals(true, last[27]);
    }
}
