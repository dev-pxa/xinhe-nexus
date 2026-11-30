package com.xinhe.nexus.management.auth;

import com.xinhe.nexus.management.service.ManagementException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import tools.jackson.databind.JsonNode;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

@Component
class FeishuOAuth {
    final String appId;
    final String tenant;
    final String callback;
    private final String secret;
    private final RestClient http;

    @org.springframework.beans.factory.annotation.Autowired
    FeishuOAuth(
            @Value("${feishu.app.id:}") String appId,
            @Value("${feishu.app.secret:}") String secret,
            @Value("${feishu.tenant.key:}") String tenant,
            @Value("${feishu.redirect.uri:https://nexus.glowlink.ren/api/auth/feishu/callback}")
                    String callback) {
        this(appId, secret, tenant, callback, client());
    }

    FeishuOAuth(String appId, String secret, String tenant, String callback, RestClient http) {
        this.appId = appId;
        this.secret = secret;
        this.tenant = tenant;
        this.callback = callback;
        this.http = http;
    }

    private static RestClient client() {
        var factory =
                new JdkClientHttpRequestFactory(
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        factory.setReadTimeout(Duration.ofSeconds(10));
        return RestClient.builder()
                .baseUrl("https://open.feishu.cn")
                .requestFactory(factory)
                .build();
    }

    String authorize(String state) {
        if (appId.isBlank() || secret.isBlank() || tenant.isBlank())
            throw new ManagementException(HttpStatus.SERVICE_UNAVAILABLE, "飞书免登尚未配置，请联系平台管理员");
        return UriComponentsBuilder.fromUriString(
                        "https://accounts.feishu.cn/open-apis/authen/v1/authorize")
                .queryParam("client_id", appId)
                .queryParam("response_type", "code")
                .queryParam("state", state)
                .queryParam("redirect_uri", "{callback}")
                .encode()
                .buildAndExpand(callback)
                .toUriString();
    }

    record Identity(String userId, String openId, String name) {}

    Identity identify(String code) {
        JsonNode token;
        JsonNode info;
        try {
            token =
                    http.post()
                            .uri("/open-apis/authen/v2/oauth/token")
                            .body(
                                    Map.of(
                                            "grant_type",
                                            "authorization_code",
                                            "client_id",
                                            appId,
                                            "client_secret",
                                            secret,
                                            "code",
                                            code,
                                            "redirect_uri",
                                            callback))
                            .retrieve()
                            .body(JsonNode.class);
            if (token == null || token.path("access_token").asString("").isBlank())
                throw new IllegalStateException();
            info =
                    http.get()
                            .uri("/open-apis/authen/v1/user_info")
                            .headers(h -> h.setBearerAuth(token.path("access_token").asString()))
                            .retrieve()
                            .body(JsonNode.class);
            if (info == null || info.path("code").asInt(-1) != 0) throw new IllegalStateException();
        } catch (RuntimeException error) {
            throw new ManagementException(HttpStatus.BAD_GATEWAY, "飞书身份验证失败，请重新进入");
        }
        var data = info.path("data");
        if (!tenant.equals(data.path("tenant_key").asString("")))
            throw new ManagementException(HttpStatus.FORBIDDEN, "此飞书身份不属于当前企业");
        String userId = data.path("user_id").asString("");
        if (userId.isBlank())
            throw new ManagementException(
                    HttpStatus.FORBIDDEN, "飞书未返回 user_id，请管理员开通获取用户 User ID 权限并发布应用");
        return new Identity(
                userId, data.path("open_id").asString(""), data.path("name").asString("飞书用户"));
    }
}
