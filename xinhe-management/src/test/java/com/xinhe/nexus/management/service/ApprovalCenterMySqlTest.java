package com.xinhe.nexus.management.service;

import static org.junit.jupiter.api.Assertions.*;

import com.xinhe.nexus.management.auth.*;
import com.xinhe.nexus.management.service.ApprovalCenterService.*;
import java.time.LocalDate;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named = "XINHE_LEAVE_TEST_JDBC_URL", matches = ".+")
class ApprovalCenterMySqlTest {
    private JdbcTemplate db;
    private ApprovalCenterService center;
    private ManagementUser login;
    private TransactionTemplate tx;

    @BeforeEach
    void setup() {
        var ds = new DriverManagerDataSource(System.getenv("XINHE_LEAVE_TEST_JDBC_URL"),
            System.getenv("XINHE_LEAVE_TEST_DB_USER"), System.getenv("XINHE_LEAVE_TEST_DB_PASSWORD"));
        Flyway.configure().dataSource(ds).load().migrate();
        db = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        var users = new UserAccountRepository(db, "XINHE");
        var punches = new AttendanceService(db);
        center = new ApprovalCenterService(new NamedParameterJdbcTemplate(db), users,
            new AttendanceLeaveService(db, punches), punches,
            new PersonalProfileService(db, new tools.jackson.databind.ObjectMapper(), new ProfileDataCrypto("test")),
            new ExpenseService(db, "/tmp"), new CrmSalesService(db));
        login = new ManagementUser(91001, 91101L, "甲", "a", "经理", List.of("COMPANY_USER"), List.of(), false, 1);
    }

    private void fixture() {
        db.update("INSERT INTO sys_company(id,company_code,company_name) "
                  + "VALUES(91101,'AC_A','甲'),(91102,'AC_B','乙'),(91103,'AC_C','丙')");
        db.update("""
                INSERT INTO sys_user(id,account_link_id,display_name,password_hash) VALUES
                (91001,91001,'甲身份','x'),(91002,91001,'乙身份','x'),(91003,91003,'无关联','x'),(91004,91004,'申请人','x')
                """);
        db.update("""
                INSERT INTO sys_user_company(user_id,company_id,is_company_admin) VALUES
                (91001,91101,0),(91002,91102,1),(91003,91103,1),(91004,91102,0)
                """);
        db.update("""
                INSERT INTO oa_expense_claim(id,company_id,claim_no,applicant_user_id,current_reviewer_id,status,submitted_at)
                VALUES(91005,91101,'AC-BX-A',91004,91001,'PENDING','2026-11-01'),
                      (91006,91101,'AC-BX-X',91004,NULL,'REVIEWING','2026-11-01'),
                      (91007,91103,'AC-BX-C',91004,91003,'PENDING','2026-11-01')
                """);
        db.update("""
                INSERT INTO oa_attendance_leave_request(id,company_id,applicant_id,applicant_name,department_name,leave_type,
                    start_date,end_date,reason,manager_id,manager_name,final_reviewer_id,final_reviewer_name,status)
                VALUES(91005,91102,91004,'申请人','销售','SICK','2026-11-01','2026-11-02','休假',91003,'主管',91002,'乙身份','PENDING_FINAL')
                """);
        db.update("""
                INSERT INTO hr_employee_profile_change_request(id,company_id,profile_id,user_id,applicant_user_id,approver_user_id,before_data,after_data)
                VALUES(91005,91102,1,91004,91004,91002,'{}','{"gender":"MALE"}'),
                      (91006,91101,1,91004,91004,91001,'{}','{}'),
                      (91007,91102,1,91002,91002,91002,'{}','{}')
                """);
        db.update("""
                INSERT INTO oa_attendance_correction_request(id,company_id,user_id,approver_user_id,attendance_date,requested_punch_time,reason)
                VALUES(91005,91102,91004,91002,'2026-11-02','2026-11-02 09:00','补打卡')
                """);
        db.update("""
                INSERT INTO crm_sales_order(id,company_id,application_no,customer_name_snapshot,salesperson_user_id,
                    approval_status,approver_user_id,created_by,updated_by)
                VALUES(91005,91102,'AC-XS','客户',91004,'PENDING_APPROVAL',91002,91004,91004)
                """);
    }
    private Map<String, Object> list() {
        return center.tasks(login, null, null, null, null, null, 1, 20);
    }
    private void scenario(Runnable run) {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            fixture();
            run.run();
        });
    }

    @Test
    void listsFiveKindsWithIndependentRolesStablePaginationAndFilters() {
        scenario(() -> {
            assertEquals(5L, list().get("total"));
            assertEquals(2, ((List<?>) list().get("companies")).size());
            var rows = (List<?>) list().get("items");
            assertEquals(5, rows.size());
            for (Kind type : Kind.values()) {
                var page = center.tasks(login, null, type, null, null, null, 1, 20);
                assertEquals(1L, page.get("total"), type.name());
                assertFalse(((Map<?,?>)((List<?>)page.get("items")).get(0)).containsKey("beforeData"));
                long company = type == Kind.EXPENSE ? 91101 : 91102;
                long account = type == Kind.EXPENSE ? 91001 : 91002;
                assertNotNull(center.detail(login, company, account, type, 91005).get("data"));
            }
            assertEquals(1L,
                center
                    .tasks(login, 91101L, null, "AC-BX", LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-01"),
                        1, 10)
                    .get("total"));
            assertEquals(rows.subList(2, 4), center.tasks(login, null, null, null, null, null, 2, 2).get("items"));
            assertEquals(0L, center.tasks(login, 91103L, null, null, null, null, 1, 10).get("total"));
        });
    }

    @Test
    void rejectsWithLocalReviewerAndPreventsRepeatAndStaleDecisions() {
        scenario(() -> {
            var reject = new Decision(false, "请补充凭证", 0, "PENDING");
            assertThrows(ManagementException.class,
                ()
                    -> center.decide(
                        login, 91102, 91002, Kind.PROFILE, 91005, new Decision(false, " ", 0, "PENDING")));
            center.decide(login, 91102, 91002, Kind.PROFILE, 91005, reject);
            assertEquals(91002L,
                db.queryForObject(
                    "SELECT reviewed_by FROM hr_employee_profile_change_request WHERE id=91005", Long.class));
            assertThrows(
                ManagementException.class, () -> center.decide(login, 91102, 91002, Kind.PROFILE, 91005, reject));
            assertThrows(ManagementException.class,
                ()
                    -> center.decide(
                        login, 91102, 91002, Kind.SALES, 91005, new Decision(true, "", 3, "PENDING_APPROVAL")));
            center.decide(login, 91102, 91002, Kind.SALES, 91005, new Decision(true, "", 0, "PENDING_APPROVAL"));
            assertEquals(1,
                db.queryForObject("SELECT COUNT(*) FROM erp_sales_fulfillment_order WHERE company_id=91102 AND "
                                  + "crm_sales_order_id=91005",
                    Integer.class));
            center.decide(login, 91102, 91002, Kind.CORRECTION, 91005, reject);
            center.decide(
                login, 91102, 91002, Kind.LEAVE, 91005, new Decision(false, "日期有误", null, "PENDING_FINAL"));
            assertEquals(1L, list().get("total"));
        });
    }

    @Test
    void advancesExpenseToFinalRoleAndValidatesVersion() {
        scenario(() -> {
            db.update("INSERT INTO oa_expense_approval_node(claim_id,approval_round,sequence_no,node_type) "
                      + "VALUES(91005,0,1,'DEPARTMENT_MANAGER'),(91005,0,2,'FINAL_APPROVER')");
            assertThrows(ManagementException.class,
                () -> center.decide(login, 91101, 91001, Kind.EXPENSE, 91005, new Decision(true, "", 9, "PENDING")));
            center.decide(login, 91101, 91001, Kind.EXPENSE, 91005, new Decision(true, "", 0, "PENDING"));
            assertThrows(ManagementException.class, () -> center.detail(login, 91101, 91001, Kind.EXPENSE, 91005));
            db.update("UPDATE sys_user_company SET is_company_admin=1 WHERE user_id=91001");
            center.decide(login, 91101, 91001, Kind.EXPENSE, 91005, new Decision(true, "已核验", 1, "REVIEWING"));
            assertEquals(
                "APPROVED", db.queryForObject("SELECT status FROM oa_expense_claim WHERE id=91005", String.class));
        });
    }

    @Test
    void supportsLegacyMembershipsAndDeduplicatesEligibleAssignments() {
        scenario(() -> {
            db.update("INSERT INTO sys_user_company(user_id,company_id,is_company_admin) VALUES(91001,91102,1)");
            var result = center.tasks(login, 91102L, Kind.SALES, null, null, null, 1, 20);
            assertEquals(1L, result.get("total"));
            db.update("UPDATE sys_user SET status='DISABLED' WHERE id=91002");
            assertNotNull(center.detail(login, 91102, 91001, Kind.SALES, 91005));
            assertThrows(ManagementException.class, () -> center.detail(login, 91102, 91002, Kind.SALES, 91005));
        });
    }

    @Test
    void deniesWrongIdentityRevokedRolesUnlinkedDisabledAndForeignAttachments() {
        scenario(() -> {
            assertThrows(ManagementException.class, () -> center.detail(login, 91102, 91001, Kind.PROFILE, 91005));
            assertThrows(ManagementException.class, () -> center.detail(login, 91103, 91003, Kind.EXPENSE, 91007));
            assertThrows(ManagementException.class, () -> center.receipt(login, 91101, 91001, 91005, 1234));
            db.update("UPDATE sys_user_company SET is_company_admin=0 WHERE user_id=91002");
            assertThrows(ManagementException.class, () -> center.detail(login, 91102, 91002, Kind.PROFILE, 91005));
            assertThrows(ManagementException.class,
                ()
                    -> center.decide(
                        login, 91102, 91002, Kind.LEAVE, 91005, new Decision(true, "", null, "PENDING_FINAL")));
            db.update("UPDATE sys_user_company SET is_company_admin=1 WHERE user_id=91002");
            db.update("UPDATE sys_user SET account_link_id=id WHERE id=91002");
            assertThrows(ManagementException.class,
                ()
                    -> center.decide(
                        login, 91102, 91002, Kind.PROFILE, 91005, new Decision(false, "原因", null, "PENDING")));
            db.update("UPDATE sys_user SET account_link_id=91001 WHERE id=91002");
            db.update("UPDATE sys_company SET status='DISABLED' WHERE id=91102");
            assertEquals(1L, list().get("total"));
        });
    }
}
