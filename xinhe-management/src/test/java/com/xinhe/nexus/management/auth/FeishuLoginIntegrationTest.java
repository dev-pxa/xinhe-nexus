package com.xinhe.nexus.management.auth;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.xinhe.nexus.management.service.ManagementException;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

@EnabledIfEnvironmentVariable(named = "XINHE_PHONE_TEST_REDIS_HOST", matches = ".+")
class FeishuLoginIntegrationTest {
    @Test
    void oauthBindingSelectionSessionAndAdminUnlink() throws Exception {
        var source =
                new DriverManagerDataSource(
                        System.getenv("XINHE_LEAVE_TEST_JDBC_URL"),
                        System.getenv("XINHE_LEAVE_TEST_DB_USER"),
                        System.getenv("XINHE_LEAVE_TEST_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        var db = new JdbcTemplate(source);
        var redis =
                new LettuceConnectionFactory(System.getenv("XINHE_PHONE_TEST_REDIS_HOST"), 6379);
        redis.afterPropertiesSet();
        var passwords = new BCryptPasswordEncoder(4);
        var accounts = new UserAccountRepository(db, "XINHE");
        var client = RestClient.builder().baseUrl("https://open.feishu.cn");
        var mock = MockRestServiceServer.bindTo(client).build();
        var provider =
                new FeishuOAuth(
                        "cli_test",
                        "test-only",
                        "tenant",
                        "https://nexus.test/api/auth/feishu/callback",
                        client.build());
        var bindings = new FeishuBindings(db, provider, accounts);
        var store = new StringRedisTemplate(redis);
        var auth = new ManagementAuthService(store, accounts, passwords);
        var controller = new FeishuController(provider, bindings, auth, store, new ObjectMapper());
        var actor =
                new ManagementUser(
                        666,
                        null,
                        null,
                        "test_admin",
                        "管理员",
                        List.of("PLATFORM_ADMIN"),
                        List.of("*"),
                        false,
                        1);
        try {
            db.update(
                    "INSERT INTO sys_company(id,company_code,company_name)"
                            + " VALUES(86701,'FS_TEST_A','甲公司'),(86702,'FS_TEST_B','乙公司')");
            db.update(
                    "INSERT INTO sys_user(id,phone,display_name,password_hash,account_link_id)"
                        + " VALUES(86701,'13867890123','测试绑定',?,86701),(86702,'13867890123','测试绑定',?,86701)",
                    passwords.encode("first-password"),
                    passwords.encode("other-password"));
            db.update(
                    "INSERT INTO sys_user_company(user_id,company_id)"
                            + " VALUES(86701,86701),(86702,86702)");

            var nativeRequest = new MockHttpServletRequest();
            var nativeResponse = new MockHttpServletResponse();
            var launch = (Map<?, ?>) controller.nativeStart(nativeRequest, nativeResponse).data();
            assertEquals("cli_test",launch.get("appId"));
            String nativeFlow = (String) launch.get("flow");
            var nativeCode = new FeishuController.NativeCode(nativeFlow,"native-code");
            assertTrue(assertThrows(ManagementException.class, () -> controller.nativeComplete(nativeCode,nativeRequest,nativeResponse)).getMessage().contains("当前窗口"));
            nativeRequest.setCookies(nativeResponse.getCookie("xinhe_fs_"+nativeFlow));
            mock.expect(requestTo("https://open.feishu.cn/open-apis/authen/v2/oauth/token"))
                    .andExpect(jsonPath("$.code").value("native-code"))
                    .andExpect(jsonPath("$.redirect_uri").doesNotExist())
                    .andRespond(withSuccess("{\"access_token\":\"native-token\"}",MediaType.APPLICATION_JSON));
            mock.expect(requestTo("https://open.feishu.cn/open-apis/authen/v1/user_info"))
                    .andExpect(header("Authorization","Bearer native-token"))
                    .andRespond(withSuccess("{\"code\":0,\"data\":{\"tenant_key\":\"tenant\",\"user_id\":\"new-employee\"}}",MediaType.APPLICATION_JSON));
            controller.nativeComplete(nativeCode,nativeRequest,nativeResponse);
            var initial = new FeishuController.Input(nativeFlow,null,null,null,null);
            assertEquals("bind", ((Map<?,?>) controller.session(initial,nativeRequest,nativeResponse).data()).get("step"));
            assertTrue(assertThrows(ManagementException.class, () -> controller.nativeComplete(nativeCode,nativeRequest,nativeResponse)).getMessage().contains("已使用"));
            mock.verify();
            mock.reset();

            var req = new MockHttpServletRequest();
            var res = new MockHttpServletResponse();
            controller.start(req, res);
            String flow =
                    UriComponentsBuilder.fromUriString(res.getRedirectedUrl())
                            .build()
                            .getQueryParams()
                            .getFirst("state");
            var cookie = res.getCookie("xinhe_fs_" + flow);
            assertTrue(cookie.isHttpOnly());
            assertTrue(cookie.getSecure());
            var bad = new MockHttpServletResponse();
            controller.callback(flow, "code", req, bad);
            assertTrue(bad.getRedirectedUrl().contains("feishuError"));
            req.setCookies(cookie);
            mock.expect(requestTo("https://open.feishu.cn/open-apis/authen/v2/oauth/token"))
                    .andExpect(jsonPath("$.code").value("abc"))
                    .andExpect(jsonPath("$.client_secret").value("test-only"))
                    .andRespond(
                            withSuccess(
                                    "{\"access_token\":\"mock-user-token\"}",
                                    MediaType.APPLICATION_JSON));
            mock.expect(requestTo("https://open.feishu.cn/open-apis/authen/v1/user_info"))
                    .andExpect(header("Authorization", "Bearer mock-user-token"))
                    .andRespond(
                            withSuccess(
                                    "{\"code\":0,\"data\":{\"user_id\":\"fs-employee\",\"open_id\":\"open_test\",\"tenant_key\":\"tenant\",\"name\":\"飞书测试\"}}",
                                    MediaType.APPLICATION_JSON));
            res = new MockHttpServletResponse();
            controller.callback(flow, "abc", req, res);
            assertEquals("/login?feishu=" + flow, res.getRedirectedUrl());
            mock.verify();
            res = new MockHttpServletResponse();
            controller.callback(flow, "abc", req, res);
            assertTrue(res.getRedirectedUrl().contains("feishuError"));
            var pending = new FeishuController.Input(flow, null, null, null, null);
            var choose = new FeishuController.Input(flow, 86702L, 86702L, null, null);
            assertEquals(
                    "bind", ((Map<?, ?>) controller.session(pending, req, res).data()).get("step"));
            assertThrows(ManagementException.class, () -> controller.bind(choose, req));
            assertThrows(
                    ManagementException.class,
                    () ->
                            controller.verify(
                                    new FeishuController.Input(
                                            flow, null, null, "13867890123", "wrong"),
                                    req));
            var proof =
                    new FeishuController.Input(flow, null, null, "13867890123", "first-password");
            controller.verify(proof, req);
            assertThrows(ManagementException.class, () -> controller.bind(choose, req));
            controller.verify(proof, req);
            controller.bind(new FeishuController.Input(flow, 86701L, null, null, null), req);
            var options = (Map<?, ?>) controller.session(pending, req, res).data();
            assertEquals("company", options.get("step"));
            assertEquals(2, ((List<?>) options.get("companies")).size());
            var output = new MockHttpServletResponse();
            assertThrows(
                    ManagementException.class,
                    () ->
                            controller.session(
                                    new FeishuController.Input(flow, 86702L, 5L, null, null),
                                    req,
                                    output));
            var signed = (Map<?, ?>) controller.session(choose, req, output).data();
            assertEquals(86702L, ((ManagementUser) signed.get("user")).companyId());
            assertThrows(ManagementException.class, () -> controller.session(choose, req, output));
            req.setCookies(output.getCookie(AuthConstants.COOKIE_NAME));
            var employee = auth.currentUser(req);
            assertEquals(86702L, employee.id());
            assertThrows(ManagementException.class, () -> bindings.search(employee, "", "", 1));
            long id =
                    db.queryForObject(
                            "SELECT id FROM sys_feishu_identity WHERE user_id=86701", Long.class);
            assertThrows(ManagementException.class, () -> bindings.unlink(employee, id));
            assertTrue(
                    ((Number) bindings.search(actor, "测试绑定", "bound", 1).get("total")).intValue()
                            > 0);
            var identity = new FeishuOAuth.Identity("fs-employee", "open_test", "测试");
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM sys_feishu_identity WHERE id=? AND"
                                + " feishu_user_id='fs-employee' AND app_id IS NULL AND open_id IS"
                                + " NULL",
                            Integer.class,
                            id));
            var otherApp =
                    new FeishuBindings(
                            db,
                            new FeishuOAuth(
                                    "app-two",
                                    "secret",
                                    "tenant",
                                    "https://example.test/callback",
                                    client.build()),
                            accounts);
            var otherIdentity = new FeishuOAuth.Identity("fs-employee", "different-open-id", "测试");
            assertEquals(2, otherApp.choices(otherIdentity).size());
            var foreignTenant =
                    new FeishuBindings(
                            db,
                            new FeishuOAuth(
                                    "app-two",
                                    "secret",
                                    "other-tenant",
                                    "https://example.test/callback",
                                    client.build()),
                            accounts);
            assertTrue(foreignTenant.choices(otherIdentity).isEmpty());
            assertThrows(ManagementException.class, () -> foreignTenant.unlink(actor, id));
            db.update(
                    "UPDATE sys_feishu_identity SET"
                        + " feishu_user_id=NULL,app_id='cli_test',open_id='open_test' WHERE id=?",
                    id);
            assertTrue(otherApp.choices(identity).isEmpty());
            assertEquals(2, bindings.choices(identity).size());
            assertEquals(2, otherApp.choices(otherIdentity).size());
            assertThrows(
                    ManagementException.class,
                    () ->
                            bindings.bind(
                                    new FeishuOAuth.Identity("other-user", "other", "第二人"),
                                    86701,
                                    accounts.findById(86701).authVersion()));
            db.update("UPDATE sys_user SET status='DISABLED' WHERE id=86701");
            assertThrows(ManagementException.class, () -> bindings.choices(identity));
            bindings.unlink(actor, id);
            assertTrue(bindings.choices(identity).isEmpty());
            assertEquals(
                    2,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM sys_operation_log WHERE"
                                    + " target_type='FEISHU_BINDING' AND target_id='86701'",
                            Integer.class));
        } finally {
            redis.destroy();
            db.update("DELETE FROM sys_feishu_identity WHERE user_id=86701");
            db.update(
                    "DELETE FROM sys_operation_log WHERE target_type='FEISHU_BINDING' AND"
                            + " target_id='86701'");
            db.update("DELETE FROM sys_user_company WHERE user_id IN (86701,86702)");
            db.update("DELETE FROM sys_user WHERE id IN (86701,86702)");
            db.update("DELETE FROM sys_company WHERE id IN (86701,86702)");
        }
    }
}
