package com.xinhe.nexus.management.auth;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.xinhe.nexus.management.service.ManagementException;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class FeishuOAuthTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"tenantB,此飞书身份不属于当前企业", "tenantA,飞书未返回 user_id"})
    void rejectsForeignTenantOrMissingEmployeeId(String tenant, String reason) {
        var builder = RestClient.builder().baseUrl("https://open.feishu.cn");
        var provider = MockRestServiceServer.bindTo(builder).build();
        var oauth =
                new FeishuOAuth(
                        "cli", "local", "tenantA", "https://nexus.test/callback", builder.build());
        provider.expect(requestTo("https://open.feishu.cn/open-apis/authen/v2/oauth/token"))
                .andRespond(
                        withSuccess(
                                "{\"access_token\":\"test-token\"}", MediaType.APPLICATION_JSON));
        provider.expect(requestTo("https://open.feishu.cn/open-apis/authen/v1/user_info"))
                .andRespond(
                        withSuccess(
                                "{\"code\":0,\"data\":{\"tenant_key\":\""
                                        + tenant
                                        + "\",\"open_id\":\"other\"}}",
                                MediaType.APPLICATION_JSON));
        var error = assertThrows(ManagementException.class, () -> oauth.identify("code"));
        assertEquals(HttpStatus.FORBIDDEN, error.status());
        assertTrue(error.getMessage().contains(reason));
        provider.verify();
    }

    @Test
    void missingConfigurationFailsBeforeAuthorization() {
        var oauth =
                new FeishuOAuth(
                        "cli", "", "tenant", "https://nexus.test/callback", RestClient.create());
        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                assertThrows(ManagementException.class, () -> oauth.authorize("test")).status());
    }
}
