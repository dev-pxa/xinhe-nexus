package com.xinhe.nexus.management.auth;

import com.xinhe.nexus.common.api.ApiResponse;
import com.xinhe.nexus.management.service.ManagementException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.util.UriComponentsBuilder;

import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;

@RestController
class FeishuController {
    private final FeishuOAuth oauth;
    private final FeishuBindings bindings;
    private final ManagementAuthService auth;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private static final Duration TTL = Duration.ofMinutes(8);

    FeishuController(
            FeishuOAuth oauth,
            FeishuBindings bindings,
            ManagementAuthService auth,
            StringRedisTemplate redis,
            ObjectMapper json) {
        this.oauth = oauth;
        this.bindings = bindings;
        this.auth = auth;
        this.redis = redis;
        this.json = json;
    }

    @PostMapping(value = "/api/auth/feishu/native/start", consumes = "application/json")
    ApiResponse<?> nativeStart(HttpServletRequest req, HttpServletResponse res) {
        oauth.requireConfigured();
        String flow = UUID.randomUUID().toString();
        String browser = UUID.randomUUID().toString();
        auth.logout(req, res);
        redis.opsForValue().set(key(flow, browser, "native-state"), "1", TTL);
        cookie(res, flow, browser, TTL);
        res.setHeader("Cache-Control", "no-store");
        return ApiResponse.success(Map.of("flow", flow, "appId", oauth.appId));
    }

    record NativeCode(String flow, String code) {}

    @PostMapping(value = "/api/auth/feishu/native/complete", consumes = "application/json")
    ApiResponse<?> nativeComplete(@RequestBody NativeCode input, HttpServletRequest req, HttpServletResponse res) {
        String browser = browser(input.flow(), req);
        if (input.code() == null || input.code().isBlank())
            throw new ManagementException(HttpStatus.BAD_REQUEST, "飞书未完成身份授权，请重新验证");
        if (redis.opsForValue().getAndDelete(key(input.flow(), browser, "native-state")) == null)
            throw staleAuthorization();
        var identity = oauth.identify(input.code(), false);
        redis.opsForValue().set(key(input.flow(), browser, "identity"), json.writeValueAsString(identity), TTL);
        cookie(res, input.flow(), browser, TTL);
        res.setHeader("Cache-Control", "no-store");
        return ApiResponse.success(true);
    }

    @GetMapping("/api/auth/feishu/start")
    void start(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String flow = UUID.randomUUID().toString();
        try {
            String url = oauth.authorize(flow);
            String browser = UUID.randomUUID().toString();
            redis.opsForValue().set(key(flow, browser, "state"), "1", TTL);
            cookie(res, flow, browser, TTL);
            auth.logout(req, res);
            res.sendRedirect(url);
        } catch (ManagementException e) {
            error(res, e.getMessage());
        }
    }

    @GetMapping("/api/auth/feishu/callback")
    void callback(
            @RequestParam(defaultValue = "") String state,
            @RequestParam(defaultValue = "") String code,
            HttpServletRequest req,
            HttpServletResponse res)
            throws IOException {
        try {
            String browser = browser(state, req);
            if (redis.opsForValue().getAndDelete(key(state, browser, "state")) == null)
                throw staleAuthorization();
            if (code.isBlank()) throw new ManagementException(HttpStatus.UNAUTHORIZED, "飞书授权未完成");
            var identity = oauth.identify(code);
            redis.opsForValue()
                    .set(key(state, browser, "identity"), json.writeValueAsString(identity), TTL);
            res.setHeader("Cache-Control", "no-store");
            res.setHeader("Referrer-Policy", "no-referrer");
            res.sendRedirect("/login?feishu=" + state);
        } catch (ManagementException e) {
            error(res, e.getMessage());
        }
    }

    private void error(HttpServletResponse res, String message) throws IOException {
        res.sendRedirect(
                UriComponentsBuilder.fromPath("/login")
                        .queryParam("feishuError", "{reason}")
                        .encode()
                        .buildAndExpand(message)
                        .toUriString());
    }

    record Choice(long accountId, Long companyId, String companyName, String name) {
        static Choice of(ManagementUser u) {
            return new Choice(u.id(), u.companyId(), u.companyName(), u.name());
        }
    }

    record Input(String flow, Long accountId, Long companyId, String identifier, String password) {}

    @PostMapping("/api/auth/feishu/session")
    ApiResponse<?> session(
            @RequestBody Input input, HttpServletRequest req, HttpServletResponse res) {
        String browser = browser(input.flow(), req);
        var identity = identity(input.flow(), browser);
        var choices = bindings.choices(identity);
        if (choices.isEmpty())
            return ApiResponse.success(Map.of("step", "bind", "name", identity.name()));
        if (input.accountId() == null && choices.size() > 1)
            return ApiResponse.success(
                    Map.of(
                            "step",
                            "company",
                            "companies",
                            choices.stream().map(Choice::of).toList()));
        ManagementUser selected =
                input.accountId() == null
                        ? choices.getFirst()
                        : choices.stream()
                                .filter(
                                        u ->
                                                u.id() == input.accountId()
                                                        && java.util.Objects.equals(
                                                                u.companyId(), input.companyId()))
                                .findFirst()
                                .orElseThrow(
                                        () ->
                                                new ManagementException(
                                                        HttpStatus.FORBIDDEN, "所选公司不可访问"));
        if (redis.opsForValue().getAndDelete(key(input.flow(), browser, "identity")) == null)
            throw expired();
        cookie(res, input.flow(), "", Duration.ZERO);
        return ApiResponse.success(
                Map.of("step", "done", "user", auth.signIn(selected, false, req, res).user()));
    }

    @PostMapping("/api/auth/feishu/verify")
    ApiResponse<?> verify(@RequestBody Input input, HttpServletRequest req) {
        String browser = browser(input.flow(), req);
        identity(input.flow(), browser);
        var users =
                auth.verifyPassword(
                        new LoginRequest(null, input.password(), false, null, input.identifier()));
        var versions =
                users.stream()
                        .collect(
                                java.util.stream.Collectors.toMap(
                                        u -> String.valueOf(u.id()), ManagementUser::authVersion));
        redis.opsForValue()
                .set(
                        key(input.flow(), browser, "verified"),
                        json.writeValueAsString(versions),
                        TTL);
        return ApiResponse.success(users.stream().map(Choice::of).toList());
    }

    @PostMapping("/api/auth/feishu/bind")
    ApiResponse<?> bind(@RequestBody Input input, HttpServletRequest req) {
        String browser = browser(input.flow(), req);
        var identity = identity(input.flow(), browser);
        String verified = redis.opsForValue().getAndDelete(key(input.flow(), browser, "verified"));
        if (input.accountId() == null || verified == null) throw expired();
        var version = json.readTree(verified).get(String.valueOf(input.accountId()));
        if (version == null) throw expired();
        bindings.bind(identity, input.accountId(), version.asLong());
        return ApiResponse.success(true);
    }

    private FeishuOAuth.Identity identity(String flow, String browser) {
        String stored = redis.opsForValue().get(key(flow, browser, "identity"));
        if (stored == null) throw expired();
        return json.readValue(stored, FeishuOAuth.Identity.class);
    }

    private String key(String flow, String browser, String purpose) {
        return "xinhe:feishu:v2:"
                + oauth.tenant
                + ":"
                + oauth.appId
                + ":"
                + flow
                + ":"
                + browser
                + ":"
                + purpose;
    }

    private void cookie(HttpServletResponse res, String flow, String value, Duration age) {
        res.addHeader(
                "Set-Cookie",
                ResponseCookie.from("xinhe_fs_" + flow, value)
                        .path("/api/auth/feishu")
                        .httpOnly(true)
                        .secure(oauth.callback.startsWith("https://"))
                        .sameSite("Lax")
                        .maxAge(age)
                        .build()
                        .toString());
    }

    private static String browser(String flow, HttpServletRequest request) {
        if (flow == null || !flow.matches("[a-f0-9-]{36}"))
            throw expired();
        if (request.getCookies() == null) throw missingCookie();
        return Arrays.stream(request.getCookies())
                .filter(c -> c.getName().equals("xinhe_fs_" + flow))
                .map(jakarta.servlet.http.Cookie::getValue)
                .filter(v -> v.matches("[a-f0-9-]{36}"))
                .findFirst()
                .orElseThrow(FeishuController::missingCookie);
    }

    private static ManagementException missingCookie() {
        return new ManagementException(HttpStatus.UNAUTHORIZED, "当前窗口未保留本次登录凭证，请在飞书工作台重新打开应用");
    }

    private static ManagementException staleAuthorization() {
        return new ManagementException(HttpStatus.UNAUTHORIZED, "本次授权已使用或已超时，请重新验证");
    }

    private static ManagementException expired() {
        return new ManagementException(HttpStatus.UNAUTHORIZED, "飞书登录已失效，请重新验证");
    }

    @GetMapping("/api/system/feishu-bindings")
    ApiResponse<?> list(
            @RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser actor,
            @RequestParam(defaultValue = "") String keyword,
            @RequestParam(defaultValue = "") String status,
            @RequestParam(defaultValue = "1") int page) {
        return ApiResponse.success(bindings.search(actor, keyword, status, page));
    }

    @DeleteMapping("/api/system/feishu-bindings/{id}")
    ApiResponse<?> unlink(
            @RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser actor,
            @PathVariable long id) {
        bindings.unlink(actor, id);
        return ApiResponse.success(true);
    }
}
