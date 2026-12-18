package com.xinhe.nexus.management.ai;

import com.xinhe.nexus.management.auth.ManagementUser;

import okhttp3.ResponseBody;

import okio.*;

import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Mono;

import tools.jackson.databind.*;

import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.*;

/**
 * One meter per turn, one sample per HTTP request. Neither messages nor credentials are persisted.
 */
@Component
class UsageMeter {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(UsageMeter.class);

    UsageMeter(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    record Amount(Long input, Long output, Long cached, BigDecimal fee, BigDecimal savings) {}

    private static Long count(JsonNode v, String... names) {
        for (String path : names) {
            var n = v.at(path);
            if (n.isIntegralNumber() && n.canConvertToLong() && n.asLong() >= 0) return n.asLong();
        }
        return null;
    }

    static Amount price(ModelProfiles.Profile p, JsonNode u) {
        if (u == null) return new Amount(null, null, null, null, null);
        Long i = count(u, "/prompt_tokens", "/input_tokens"),
                o = count(u, "/completion_tokens", "/output_tokens"),
                c =
                        count(
                                u,
                                "/prompt_tokens_details/cached_tokens",
                                "/input_tokens_details/cached_tokens",
                                "/cached_tokens",
                                "/cache_read_input_tokens",
                                "/prompt_cache_hit_tokens");
        if (i == null || o == null) return new Amount(i, o, null, null, null);
        if (c == null || c > i) return new Amount(i, o, null, null, null);
        Long created =
                count(
                        u,
                        "/prompt_tokens_details/cache_creation_input_tokens",
                        "/cache_creation_input_tokens",
                        "/prompt_tokens_details/cache_write_tokens");
        if (created != null && created > 0) return new Amount(i, o, c, null, null);
        var saving =
                p.inputPrice()
                        .subtract(p.cachePrice())
                        .multiply(BigDecimal.valueOf(c))
                        .movePointLeft(6);
        var full =
                p.inputPrice()
                        .multiply(BigDecimal.valueOf(i))
                        .add(p.outputPrice().multiply(BigDecimal.valueOf(o)))
                        .movePointLeft(6);
        return new Amount(i, o, c, full.subtract(saving), saving);
    }

    static boolean timedOut(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.net.SocketTimeoutException
                    || cause instanceof java.net.http.HttpTimeoutException
                    || cause instanceof java.util.concurrent.TimeoutException
                    || cause instanceof InterruptedIOException
                            && "timeout".equalsIgnoreCase(cause.getMessage())
                    || cause instanceof IllegalStateException
                            && Objects.toString(cause.getMessage(), "")
                                    .startsWith("Timeout on blocking")) return true;
        }
        return false;
    }

    class Turn {
        final ModelProfiles.Profile profile;
        final String run, task, company, user, department, device;
        final long companyId, userId, deptId;
        volatile String action;
        // The agent may wrap a failed stream without retaining the transport exception.
        volatile boolean lastRequestTimedOut;
        volatile boolean exhausted;
        final AtomicBoolean previousFailed = new AtomicBoolean();

        Turn(
                ModelProfiles.Profile profile,
                ManagementUser u,
                String run,
                String task,
                String device,
                String action) {
            this.profile = profile;
            this.run = run;
            this.task = task;
            this.device = device;
            this.action = action;
            companyId = Objects.requireNonNullElse(u.companyId(), 0L);
            userId = u.id();
            company = companyId == 0 ? "平台公共" : u.companyName();
            user = Objects.requireNonNullElse(u.name(), u.username());
            var org =
                    db.queryForList(
                            """
SELECT o.id,o.org_name FROM sys_user_position up
JOIN sys_position p ON up.position_id=p.id AND p.company_id=up.company_id
JOIN sys_org_unit o ON p.org_unit_id=o.id AND o.company_id=up.company_id
WHERE up.user_id=? AND up.company_id=? AND up.status='ENABLED' AND up.deleted_at IS NULL
AND p.deleted_at IS NULL AND o.deleted_at IS NULL AND p.status='ENABLED' AND o.status='ENABLED'
ORDER BY up.id LIMIT 1
""",
                            userId,
                            companyId);
            deptId = org.isEmpty() ? 0 : ((Number) org.getFirst().get("id")).longValue();
            department = org.isEmpty() ? "未分配部门" : org.getFirst().get("org_name").toString();
        }

        void classify(String title) {
            action = title;
            try {
                db.update("UPDATE ai_usage SET action_name=? WHERE run_id=?", title, run);
            } catch (Exception e) {
                log.warn("AI 用量分类失败 {}", run);
            }
        }

        class Sample {
            final String id = AiView.id();
            final LocalDateTime time = LocalDateTime.now(ZONE);
            final long start = System.nanoTime();
            final boolean retry = previousFailed.getAndSet(false);
            private final AtomicBoolean written = new AtomicBoolean();
            private final ByteArrayOutputStream line = new ByteArrayOutputStream();
            private JsonNode usage;
            private boolean failed, overflow, sse, quota;
            private int status;

            void parse() {
                if (!overflow && line.size() > 0) {
                    String s = line.toString(StandardCharsets.UTF_8).strip();
                    if (s.startsWith("data:")) s = s.substring(5).strip();
                    if (s.startsWith("{"))
                        try {
                            var body = json.readTree(s);
                            if (body.hasNonNull("usage")) usage = body.get("usage");
                            var code =
                                    body.path("error")
                                            .path("code")
                                            .asString(body.path("code").asString(""));
                            if (code.matches(
                                    "(?i).*(FreeTierOnly|AllocationQuota|insufficient_quota|quota_exhausted|Arrearage).*"))
                                quota = true;
                            if (body.hasNonNull("error")
                                    || body.hasNonNull("code") && !body.has("output"))
                                failed = true;
                        } catch (Exception ignored) {
                        }
                }
                line.reset();
                overflow = false;
            }

            void accept(byte[] data, int offset, int size) {
                for (int j = offset; j < offset + size; j++) {
                    if (sse && data[j] == '\n') parse();
                    else if (line.size() < 4 * 1024 * 1024) line.write(data[j]);
                    else overflow = true;
                }
            }

            String result(Throwable error) {
                if (quota) return "额度不足";
                if (status == 429) return "限流";
                if (status == 402) return "额度不足";
                if (status == 401 || status == 403) return "鉴权失败";
                if (status == 408 || status == 504 || timedOut(error)) return "超时";
                if (error != null) return "连接中断";
                return failed || status >= 400 ? "服务错误" : "成功";
            }

            // OkHttp converts cancellation into InterruptedIOException("timeout") only after
            // the interceptor returns. Distinguish deadline cancellation from an early stop.
            void finishHttp(okhttp3.Interceptor.Chain chain, Throwable error) {
                var call = chain.call();
                if (call != null && call.isCanceled()) {
                    long timeout = call.timeout().timeoutNanos();
                    // The call timer starts just before this interceptor is entered.
                    long tolerance = Math.min(Duration.ofMillis(100).toNanos(), timeout / 20);
                    if (timeout > 0 && System.nanoTime() - start >= timeout - tolerance)
                        error = new InterruptedIOException("timeout");
                }
                finish(error);
            }

            void acceptBuffer(org.springframework.core.io.buffer.DataBuffer buffer) {
                byte[] bytes = new byte[buffer.readableByteCount()];
                buffer.toByteBuffer(
                        buffer.readPosition(), java.nio.ByteBuffer.wrap(bytes), 0, bytes.length);
                accept(bytes, 0, bytes.length);
            }

            private Mono<Long> remainingTime() {
                long nanos = QwenAgent.MODEL_TIMEOUT.toNanos() - (System.nanoTime() - start);
                return Mono.delay(Duration.ofNanos(Math.max(0, nanos)));
            }

            reactor.core.publisher.Flux<org.springframework.core.io.buffer.DataBuffer> observe(
                    reactor.core.publisher.Flux<org.springframework.core.io.buffer.DataBuffer>
                            body) {
                // Stream chunks share one deadline with the response headers.
                return body.timeout(remainingTime(), ignored -> remainingTime())
                        .doOnNext(this::acceptBuffer)
                        .doOnError(this::finish)
                        .doFinally(signal -> finish(null));
            }

            void finish(Throwable error) {
                if (!written.compareAndSet(false, true)) return;
                parse();
                String result = result(error);
                lastRequestTimedOut = "超时".equals(result);
                exhausted = "额度不足".equals(result);
                previousFailed.set(!result.equals("成功"));
                try {
                    var a = price(profile, usage);
                    db.update(
                            """
INSERT INTO ai_usage(id,run_id,task_id,occurred,company_id,company_name,dept_id,dept_name,user_id,user_name,
action_name,device,profile_id,provider,model_name,revision,input_price,output_price,cache_price,
input_tokens,output_tokens,cache_tokens,fee,savings,duration_ms,result,retry)
VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
""",
                            id,
                            run,
                            task,
                            time,
                            companyId,
                            company,
                            deptId,
                            department,
                            userId,
                            user,
                            action,
                            device,
                            profile.id(),
                            profile.provider(),
                            profile.modelName(),
                            profile.revision(),
                            profile.inputPrice(),
                            profile.outputPrice(),
                            profile.cachePrice(),
                            a.input(),
                            a.output(),
                            a.cached(),
                            a.fee(),
                            a.savings(),
                            (System.nanoTime() - start) / 1000000,
                            result,
                            retry);
                } catch (Exception e) {
                    log.error("AI 用量写入失败 {} {}", id, e.getClass().getSimpleName());
                }
            }
        }

        okhttp3.Response intercept(okhttp3.Interceptor.Chain chain) throws IOException {
            Sample sample = new Sample();
            try {
                var response = chain.proceed(chain.request());
                sample.status = response.code();
                sample.sse = response.header("Content-Type", "").contains("event-stream");
                var original = response.body();
                if (original == null) {
                    sample.finish(null);
                    return response;
                }
                var source =
                        Okio.buffer(
                                new ForwardingSource(original.source()) {
                                    @Override
                                    public long read(Buffer sink, long count) throws IOException {
                                        try {
                                            long n = super.read(sink, count);
                                            if (n < 0) sample.finish(null);
                                            else {
                                                var copy = new Buffer();
                                                sink.copyTo(copy, sink.size() - n, n);
                                                sample.accept(copy.readByteArray(), 0, (int) n);
                                            }
                                            return n;
                                        } catch (IOException e) {
                                            sample.finishHttp(chain, e);
                                            throw e;
                                        }
                                    }

                                    @Override
                                    public void close() throws IOException {
                                        try {
                                            super.close();
                                        } finally {
                                            sample.finish(null);
                                        }
                                    }
                                });
                return response.newBuilder()
                        .body(
                                new ResponseBody() {
                                    public okhttp3.MediaType contentType() {
                                        return original.contentType();
                                    }

                                    public long contentLength() {
                                        return original.contentLength();
                                    }

                                    public BufferedSource source() {
                                        return source;
                                    }
                                })
                        .build();
            } catch (IOException | RuntimeException e) {
                sample.finishHttp(chain, e);
                throw e;
            }
        }

        RestClient.Builder rest() {
            var factory = new JdkClientHttpRequestFactory();
            factory.setReadTimeout(QwenAgent.MODEL_TIMEOUT);
            return RestClient.builder()
                    .requestFactory(factory)
                    .requestInterceptor(
                            (request, body, exec) -> {
                                Sample sample = new Sample();
                                try {
                                    var response = exec.execute(request, body);
                                    sample.status = response.getStatusCode().value();
                                    byte[] bytes = response.getBody().readAllBytes();
                                    sample.accept(bytes, 0, bytes.length);
                                    sample.finish(null);
                                    return new ClientHttpResponse() {
                                        public org.springframework.http.HttpStatusCode
                                                getStatusCode() throws IOException {
                                            return response.getStatusCode();
                                        }

                                        public String getStatusText() throws IOException {
                                            return response.getStatusText();
                                        }

                                        public org.springframework.http.HttpHeaders getHeaders() {
                                            return response.getHeaders();
                                        }

                                        public InputStream getBody() {
                                            return new ByteArrayInputStream(bytes);
                                        }

                                        public void close() {
                                            response.close();
                                        }
                                    };
                                } catch (IOException | RuntimeException e) {
                                    sample.finish(e);
                                    throw e;
                                }
                            });
        }

        WebClient.Builder web() {
            return WebClient.builder()
                    .filter(
                            (request, next) -> {
                                Sample sample = new Sample();
                                return next.exchange(request)
                                        .timeout(QwenAgent.MODEL_TIMEOUT)
                                        .doOnError(sample::finish)
                                        .map(
                                                response -> {
                                                    sample.status = response.statusCode().value();
                                                    sample.sse =
                                                            String.valueOf(
                                                                            response.headers()
                                                                                    .contentType())
                                                                    .contains("event-stream");
                                                    return response.mutate()
                                                            .body(sample::observe)
                                                            .build();
                                                });
                            });
        }
    }
}
