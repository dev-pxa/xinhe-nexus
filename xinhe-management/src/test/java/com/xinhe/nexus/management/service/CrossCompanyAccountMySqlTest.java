package com.xinhe.nexus.management.service;

import static org.junit.jupiter.api.Assertions.*;

import com.xinhe.nexus.management.auth.AuthConstants;
import com.xinhe.nexus.management.auth.LoginRequest;
import com.xinhe.nexus.management.auth.ManagementAuthService;
import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.auth.UserAccountRepository;
import com.xinhe.nexus.management.service.ManagementDtos.CrossCompanyCreate;
import com.xinhe.nexus.management.service.ManagementDtos.ResetPassword;
import com.xinhe.nexus.management.service.ManagementDtos.UserCreate;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named = "XINHE_PHONE_TEST_REDIS_HOST", matches = ".+")
class CrossCompanyAccountMySqlTest {
    private static final String PHONE = "13980171501";

    @Test
    void createsExactlyOneIndependentAccountAndProfileAndLogsIntoSelectedCompany() throws Exception {
        var source = new DriverManagerDataSource(System.getenv("XINHE_LEAVE_TEST_JDBC_URL"),
                System.getenv("XINHE_LEAVE_TEST_DB_USER"), System.getenv("XINHE_LEAVE_TEST_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        var db = new JdbcTemplate(source);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var encoder = new BCryptPasswordEncoder(4);
        var management = new ManagementSystemService(db, encoder);
        var accounts = new UserAccountRepository(db, "XINHE");
        var platform = new ManagementUser(81101, null, null, "root", "平台管理员",
                List.of("PLATFORM_ADMIN"), List.of("*"), false, 0);
        var companyA = new ManagementUser(81102, 81101L, "甲公司", null, "公司管理员",
                List.of("COMPANY_ADMIN"), List.of("*"), false, 0);
        var companyB = new ManagementUser(81103, 81102L, "乙公司", null, "公司管理员",
                List.of("COMPANY_ADMIN"), List.of("*"), false, 0);
        var redis = new LettuceConnectionFactory(System.getenv("XINHE_PHONE_TEST_REDIS_HOST"), 6379);
        redis.afterPropertiesSet();
        try {
            db.update("INSERT INTO sys_company(id,company_code,company_name) VALUES (81101,'PHONE_A','甲公司'),(81102,'PHONE_B','乙公司')");
            db.update("""
                    INSERT INTO sys_org_unit(id,company_id,org_code,org_name,org_path,org_level) VALUES
                    (81101,81101,'A','甲部门','/81101/',1),(81102,81102,'B','乙部门','/81102/',1)
                    """);
            db.update("""
                    INSERT INTO sys_position(id,company_id,org_unit_id,position_code,position_name) VALUES
                    (81101,81101,81101,'A','甲岗位'),(81102,81102,81102,'B','乙岗位')
                    """);
            var create = new UserCreate(81101L, null, "测试经理", PHONE, "source@example.com", false, 81101L);
            long original = ((Number) tx.execute(it -> management.createUser(companyA, create)).get("id")).longValue();
            assertNull(db.queryForObject("SELECT username FROM sys_user WHERE id=?", String.class, original));
            db.update("""
                    INSERT INTO hr_onboarding_invitation(id,company_id,candidate_name,department_id,position_id,token_hash,status,expires_at)
                    VALUES (81101,81101,'测试经理',81101,81101,SHA2('cross-company-profile',256),'SUBMITTED','2099-01-01')
                    """);
            db.update("""
                    INSERT INTO hr_employee_profile(id,invitation_id,user_id,company_id,candidate_name,phone,email)
                    VALUES (81101,81101,?,81101,'测试经理',?,'source@example.com')
                    """, original, PHONE);
            db.update("""
                    INSERT INTO hr_employee_education(profile_id,start_month,end_month,education_level,school_name)
                    VALUES (81101,'2015-09','2019-07','BACHELOR','测试大学')
                    """);
            var onboarding = new EmployeeOnboardingService(db, encoder, new ProfileDataCrypto("test"), "test");
            db.update("""
                    INSERT INTO hr_onboarding_invitation(id,company_id,candidate_name,department_id,position_id,token_hash,status,expires_at)
                    VALUES (81102,81102,'重复号码',81102,81102,SHA2('cross-company-duplicate',256),'PENDING','2099-01-01')
                    """);
            var duplicate = new ManagementDtos.OnboardingSubmit("MALE", "1993-01-01", "OTHER", "A123456", PHONE,
                    "test@example.com", "测试地址", "联系人", "亲属", "13980171502", null, "Password123!", "Password123!", List.of());
            assertEquals(HttpStatus.CONFLICT, assertThrows(ManagementException.class,
                    () -> tx.execute(it -> onboarding.submit("cross-company-duplicate", duplicate))).status());
            assertEquals(HttpStatus.CONFLICT, assertThrows(ManagementException.class,
                    () -> tx.execute(it -> management.createUser(companyB,
                            new UserCreate(81102L, null, "重复", PHONE, null, false, 81102L)))).status());
            var clone = new CrossCompanyCreate(PHONE, original, 81101L, 81101L, 81102L, 81102L, false);
            assertEquals(HttpStatus.FORBIDDEN, assertThrows(ManagementException.class,
                    () -> management.crossCompanyAccounts(companyA, PHONE)).status());
            assertEquals(HttpStatus.FORBIDDEN, assertThrows(ManagementException.class,
                    () -> management.createCrossCompanyAccount(companyA, clone)).status());
            assertThrows(ManagementException.class, () -> tx.execute(it -> management.createCrossCompanyAccount(
                    platform, new CrossCompanyCreate(PHONE, original, 81101L, 81101L, 81102L, 81101L, false))));
            assertEquals(1, accounts.findByPhone(PHONE).size());

            var pool = Executors.newFixedThreadPool(2);
            long target;
            try {
                var start = new CountDownLatch(1);
                var jobs = java.util.stream.IntStream.range(0, 2).mapToObj(i -> pool.submit(() -> {
                    start.await();
                    try {
                        return ((Number) tx.execute(it -> management.createCrossCompanyAccount(platform, clone)).get("id")).longValue();
                    } catch (ManagementException conflict) {
                        assertEquals(HttpStatus.CONFLICT, conflict.status());
                        return 0L;
                    }
                })).toList();
                start.countDown();
                var results = List.of(jobs.get(0).get(15, TimeUnit.SECONDS), jobs.get(1).get(15, TimeUnit.SECONDS));
                assertEquals(1, results.stream().filter(id -> id > 0).count());
                target = results.stream().filter(id -> id > 0).findFirst().orElseThrow();
            } finally {
                pool.shutdownNow();
            }

            assertNotEquals(original, target);
            assertEquals(2, management.crossCompanyAccounts(platform, PHONE).size());
            long targetProfile = db.queryForObject("SELECT id FROM hr_employee_profile WHERE user_id=?", Long.class, target);
            assertNotEquals(81101, targetProfile);
            assertEquals("测试大学", db.queryForObject("SELECT school_name FROM hr_employee_education WHERE profile_id=?", String.class, targetProfile));
            assertEquals("乙岗位", onboarding.detail(companyB, targetProfile).get("positionName"));
            assertTrue(onboarding.listInvitations(companyB, null).stream()
                    .anyMatch(row -> row.get("profileId") instanceof Number id && id.longValue() == targetProfile));
            assertThrows(ManagementException.class, () -> onboarding.detail(companyA, targetProfile));
            tx.executeWithoutResult(it -> accounts.updateProfile(target, "乙公司姓名", PHONE, "target@example.com"));
            assertEquals("测试经理", accounts.findProfile(original).displayName());
            assertEquals(HttpStatus.FORBIDDEN, assertThrows(ManagementException.class,
                    () -> tx.executeWithoutResult(it -> management.resetPassword(companyB, target, new ResetPassword("Reset123!")))).status());

            var auth = new ManagementAuthService(new StringRedisTemplate(redis), accounts, encoder);
            var request = new MockHttpServletRequest();
            var response = new MockHttpServletResponse();
            assertEquals("当前用户不存在", auth.authenticate(new LoginRequest(null, "wrong", false, "13980171509"), request, response).message());
            assertEquals("密码错误", auth.authenticate(new LoginRequest(null, "wrong", false, PHONE), request, response).message());
            var login = new LoginRequest(null, ManagementSystemService.DEFAULT_USER_PASSWORD, false, null, PHONE);
            var choice = auth.authenticate(login, request, response);
            assertNull(choice.user());
            assertNull(response.getHeader("Set-Cookie"));
            assertEquals(2, choice.companies().size());
            assertNull(auth.selectCompany(choice.ticket(), 999999, request, response).user());
            assertNull(auth.selectCompany(choice.ticket(), target, request, response).user());
            choice = auth.authenticate(login, request, response);
            assertEquals(81102L, auth.selectCompany(choice.ticket(), target, request, response).user().companyId());
            String cookie = response.getHeader("Set-Cookie").split(";", 2)[0].split("=", 2)[1];
            request.setCookies(new Cookie(AuthConstants.COOKIE_NAME, cookie));
            assertEquals(target, auth.currentUser(request).id());
            assertEquals(81102L, auth.currentUser(request).companyId());
            assertEquals(HttpStatus.FORBIDDEN, assertThrows(ManagementException.class,
                    () -> management.listUsers(auth.currentUser(request), 81101L, null)).status());
            assertEquals(List.of(target, original), auth.switchAccounts(auth.currentUser(request)).stream()
                    .map(UserAccountRepository.SwitchAccount::accountId).toList());
            assertEquals(HttpStatus.FORBIDDEN, assertThrows(ManagementException.class,
                    () -> auth.switchAccount(auth.currentUser(request), original, 81102L,
                            request, new MockHttpServletResponse())).status());
            var oldIdentity = auth.currentUser(request);
            var switched = new MockHttpServletResponse();
            assertEquals(original, auth.switchAccount(oldIdentity, original, 81101L, request, switched).id());
            assertNull(auth.currentUser(request));
            assertEquals(HttpStatus.UNAUTHORIZED, assertThrows(ManagementException.class,
                    () -> auth.switchAccount(oldIdentity, original, 81101L, request, new MockHttpServletResponse())).status());
            String nextCookie = switched.getHeader("Set-Cookie").split(";", 2)[0].split("=", 2)[1];
            assertNotEquals(cookie, nextCookie);
            request.setCookies(new Cookie(AuthConstants.COOKIE_NAME, nextCookie));
            assertEquals(81101L, auth.currentUser(request).companyId());
            var staleTab = new MockHttpServletRequest("POST", "/api/system/users");
            staleTab.setCookies(new Cookie(AuthConstants.COOKIE_NAME, nextCookie));
            staleTab.addHeader("X-Xinhe-Account", target + ":81102");
            var staleResponse = new MockHttpServletResponse();
            var filter = new com.xinhe.nexus.management.auth.ManagementAuthFilter(auth, new tools.jackson.databind.ObjectMapper());
            filter.doFilter(staleTab, staleResponse, (req, res) -> fail("stale account context must not reach the handler"));
            assertEquals(409, staleResponse.getStatus());
            assertThrows(ManagementException.class, () -> auth.logout(staleTab, new MockHttpServletResponse()));
            assertEquals(original, auth.currentUser(request).id());
            db.update("UPDATE sys_user SET account_link_id=NULL WHERE id=?", target);
            assertEquals(1, auth.switchAccounts(auth.currentUser(request)).size());
            assertEquals(HttpStatus.FORBIDDEN, assertThrows(ManagementException.class,
                    () -> auth.switchAccount(auth.currentUser(request), target, 81102L,
                            request, new MockHttpServletResponse())).status());
            var recovery = new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                    new org.springframework.core.io.ClassPathResource(
                            "db/migration/V42__recover_audited_company_account_links.sql"));
            tx.executeWithoutResult(it -> {
                db.update("UPDATE sys_user SET account_link_id=NULL WHERE id=?", original);
                recovery.execute(source);
                assertEquals(List.of(original, original), db.queryForList(
                        "SELECT account_link_id FROM sys_user WHERE id IN (?,?) ORDER BY id",
                        Long.class, original, target));
            });
            assertEquals(List.of(original, target), auth.switchAccounts(auth.currentUser(request)).stream()
                    .map(UserAccountRepository.SwitchAccount::accountId).toList());
            String originalHash = accounts.findById(original).passwordHash();
            db.update("UPDATE sys_user SET phone=?, password_hash=? WHERE id=?",
                    "13980171507", encoder.encode("Different123!"), target);
            assertEquals(List.of(original, target), auth.switchAccounts(auth.currentUser(request)).stream()
                    .map(UserAccountRepository.SwitchAccount::accountId).toList());
            db.update("UPDATE sys_company SET status='DISABLED' WHERE id=81102");
            assertEquals(1, auth.switchAccounts(auth.currentUser(request)).size());
            assertEquals(HttpStatus.FORBIDDEN, assertThrows(ManagementException.class,
                    () -> auth.switchAccount(auth.currentUser(request), target, 81102L,
                            request, new MockHttpServletResponse())).status());
            db.update("UPDATE sys_company SET status='ENABLED' WHERE id=81102");
            db.update("UPDATE sys_user SET status='DISABLED' WHERE id=?", target);
            assertEquals(1, auth.switchAccounts(auth.currentUser(request)).size());
            db.update("UPDATE sys_user SET status='ENABLED' WHERE id=?", target);
            db.update("UPDATE sys_user_company SET status='DISABLED' WHERE company_id=81102 AND user_id=?", target);
            assertEquals(1, auth.switchAccounts(auth.currentUser(request)).size());
            db.update("UPDATE sys_user_company SET status='ENABLED' WHERE company_id=81102 AND user_id=?", target);
            var backToTarget = new MockHttpServletResponse();
            auth.switchAccount(auth.currentUser(request), target, 81102L, request, backToTarget);
            request.setCookies(new Cookie(AuthConstants.COOKIE_NAME,
                    backToTarget.getHeader("Set-Cookie").split(";", 2)[0].split("=", 2)[1]));
            assertEquals(target, auth.currentUser(request).id());
            db.update("UPDATE sys_user SET phone=?, password_hash=? WHERE id=?", PHONE, originalHash, target);
            db.update("UPDATE sys_user_company SET status='DISABLED' WHERE company_id=81102 AND user_id=?", target);
            assertNull(auth.currentUser(request));
            assertEquals(original, auth.authenticate(login, request, new MockHttpServletResponse()).user().id());
            assertTrue(tx.execute(it -> auth.changePassword(original, ManagementSystemService.DEFAULT_USER_PASSWORD,
                    "NewPassword123!", "NewPassword123!")).booleanValue());
            assertEquals("密码错误", auth.authenticate(login, request, new MockHttpServletResponse()).message());
            db.update("UPDATE sys_user_company SET status='ENABLED' WHERE company_id=81102 AND user_id=?", target);
            var newLogin = new LoginRequest(null, "NewPassword123!", false, PHONE);
            assertEquals(2, auth.authenticate(newLogin, request, new MockHttpServletResponse()).companies().size());
            db.update("UPDATE sys_user_company SET status='DISABLED' WHERE company_id=81102 AND user_id=?", target);
            tx.executeWithoutResult(it -> management.changeCrossCompanyPhone(platform, PHONE, original, "13980171508"));
            assertEquals("当前用户不存在", auth.authenticate(login, request, new MockHttpServletResponse()).message());
            assertEquals("13980171508", accounts.findProfile(target).phone());
        } finally {
            redis.destroy();
            db.update("DELETE FROM sys_operation_log WHERE company_id IN (81101,81102)");
            db.update("DELETE e FROM hr_employee_education e JOIN hr_employee_profile p ON p.id=e.profile_id WHERE p.company_id IN (81101,81102)");
            db.update("DELETE FROM hr_employee_profile WHERE company_id IN (81101,81102)");
            db.update("DELETE FROM hr_onboarding_invitation WHERE company_id IN (81101,81102)");
            db.update("DELETE FROM sys_user_position WHERE company_id IN (81101,81102)");
            db.update("DELETE u FROM sys_user u JOIN sys_user_company uc ON uc.user_id=u.id WHERE uc.company_id IN (81101,81102)");
            db.update("DELETE FROM sys_user_company WHERE company_id IN (81101,81102)");
            db.update("DELETE FROM sys_position WHERE company_id IN (81101,81102)");
            db.update("DELETE FROM sys_org_unit WHERE company_id IN (81101,81102)");
            db.update("DELETE FROM sys_company WHERE id IN (81101,81102)");
        }
    }
}
