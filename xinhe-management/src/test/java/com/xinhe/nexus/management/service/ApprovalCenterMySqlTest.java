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
        var punches = new AttendanceService(db, event -> {});
        center = new ApprovalCenterService(new NamedParameterJdbcTemplate(db), users,
            new AttendanceLeaveService(db, punches, event -> {}), punches,
            new PersonalProfileService(db, new tools.jackson.databind.ObjectMapper(), new ProfileDataCrypto("test"), event -> {}),
            new ExpenseService(db, "/tmp", event -> {}), new CrmSalesService(db, event -> {}));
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
    void copiedDetailsAreScopedToCompanyDocumentKindRecipientAndSubmittedVersion() {
        scenario(()->{
            var users=new UserAccountRepository(db,"XINHE");
            var leave=new AttendanceLeaveService(db,new AttendanceService(db,e->{}),e->{});
            var refs=new ApprovalReferences(db,users,center,leave);
            var applicant=users.toManagementUser(users.findById(91004L),91102L);
            db.update("UPDATE oa_attendance_leave_request SET status='APPROVED' WHERE id=91005");
            db.update("UPDATE oa_attendance_correction_request SET status='APPROVED' WHERE id=91005");
            db.update("UPDATE hr_employee_profile_change_request SET status='APPROVED',before_data=?,after_data=? WHERE id=91005",
                    "{\"gender\":\"FEMALE\",\"address\":\"unrelated-field\",\"idNumber\":\"123456789012345678\",\"emergencyContactPhone\":\"13800001111\"}",
                    "{\"gender\":\"MALE\",\"idNumber\":\"223456789012345679\",\"emergencyContactPhone\":\"13900002222\"}");
            db.update("UPDATE crm_sales_order SET approval_status='APPROVED',version=3 WHERE id=91005");
            db.update("""
                    INSERT INTO erp_sales_order(id,company_id,application_no,customer_name,phone,shipping_address,
                         status,approver_user_id,created_by,updated_by,version)
                    VALUES(91005,91102,'CC-ERP','客户','123','地址','OPEN',91002,91004,91002,3)
                    """);
            db.update("""
                    INSERT INTO erp_sales_fulfillment_order(id,company_id,crm_sales_order_id,order_no,
                            customer_name_snapshot,salesperson_user_id,created_by,updated_by)
                    VALUES(91005,91102,91005,'CC-SO','客户',91004,91002,91002)
                    """);
            db.update("""
                    INSERT INTO erp_sales_return(id,company_id,order_id,return_no,status,reason,created_by)
                    VALUES(91005,91102,91005,'CC-RT','RECEIVED','退货原因',91004)
                    """);
            for (String kind:List.of("LEAVE","CORRECTION","PROFILE","SALES","ERP","RETURN")) {
                String ref=UUID.randomUUID().toString();
                int rev=Set.of("SALES","ERP").contains(kind)?2:0;
                ApprovalCopies.save(db,applicant,kind,91005,rev,List.of(91002L));
                db.update("""
                        UPDATE approval_cc_recipient SET ref=?,status='SENT',approved_at=NOW()
                        WHERE company_id=91102 AND kind=? AND document_id=91005
                        """,ref,kind);
                var result=refs.detail(login,ref);
                assertEquals(true,result.get("ccOnly"));
                assertEquals(kind,((Map<?,?>)result.get("task")).get("type"));
                assertFalse(result.toString().contains("unrelated-field"));
                assertThrows(ManagementException.class,()->refs.detail(applicant,ref));
                assertThrows(ManagementException.class,()->refs.decide(login,ref,new Decision(true,"",0,"APPROVED")));
                if (kind.equals("PROFILE")) {
                    var data = (Map<?,?>) result.get("data");
                    assertEquals(Map.of("gender","FEMALE","idNumber","**************5678",
                            "emergencyContactPhone","*******1111"),data.get("beforeData"));
                    assertEquals(Map.of("gender","MALE","idNumber","**************5679",
                            "emergencyContactPhone","*******2222"),data.get("afterData"));
                    assertTrue(db.queryForObject("SELECT after_data FROM hr_employee_profile_change_request WHERE id=91005",
                            String.class).contains("223456789012345679"));
                }
                if (kind.equals("SALES")) {
                    db.update("UPDATE crm_sales_order SET version=4 WHERE id=91005");
                    assertThrows(ManagementException.class,()->refs.detail(login,ref));
                }
            }
        });
    }

    @Test
    void companySwitchAndNudgesUseTheCurrentNodeAndRecipientAccount() {
        scenario(() -> {
            var users = new UserAccountRepository(db, "XINHE");
            var emitted = new ArrayList<Object>();
            var sender = org.mockito.Mockito.mock(FeishuApprovalSender.class);
            var refs = new ApprovalReferences(db, users, center, new AttendanceLeaveService(db, new AttendanceService(db, emitted::add), emitted::add));
            var notifications = new ApprovalReminderService(db, users, center, emitted::add, sender, refs);
            var applicant = users.toManagementUser(users.findById(91004), 91102L);
            var manager = users.toManagementUser(users.findById(91002), 91102L);
            assertFalse(notifications.enabled(91102L));
            assertThrows(ManagementException.class, () -> notifications.configure(applicant, true));
            assertThrows(ManagementException.class, () -> notifications.nudge(applicant, Kind.LEAVE, 91005, "PENDING_FINAL"));
            notifications.configure(manager, true);
            assertFalse(notifications.enabled(91101L));
            assertThrows(ManagementException.class, () -> notifications.nudge(manager, Kind.LEAVE, 91005, "PENDING_FINAL"));
            assertThrows(ManagementException.class, () -> notifications.nudge(applicant, Kind.LEAVE, 91005, "PENDING_MANAGER"));
            notifications.nudge(applicant, Kind.LEAVE, 91005, "PENDING_FINAL");
            assertEquals(1, emitted.size());
            var event = (ApprovalReminder) emitted.getFirst();
            notifications.deliver(event);
            String ref=refs.issue(event);
            var node=refs.current(event.company(),event.kind(),event.id(),false);
            org.mockito.Mockito.verify(sender).send(event,node,ref,List.of(91002L));
            assertEquals(ref,refs.issue(new ApprovalReminder(event.company(),event.kind(),event.id(),event.node(),ApprovalReminder.Trigger.AUTOMATIC)));
            assertEquals("LEAVE", ((Map<?,?>) refs.detail(manager,ref).get("task")).get("type"));
            assertThrows(ManagementException.class,()->refs.detail(applicant,ref));
            org.mockito.Mockito.doThrow(new IllegalStateException("mock delivery failure")).when(sender).send(event,node,ref,List.of(91002L));
            assertDoesNotThrow(() -> notifications.deliver(event));
            db.update("UPDATE oa_attendance_leave_request SET status='REJECTED',final_comment='日期冲突' WHERE id=91005");
            assertThrows(ManagementException.class,()->refs.detail(manager,ref));
            var result=new ApprovalReminder(91102,Kind.LEAVE,91005,"REJECTED",ApprovalReminder.Trigger.RESULT);
            String resultRef=refs.issue(result);
            notifications.deliver(result);
            org.mockito.Mockito.verify(sender).send(result,refs.current(91102,Kind.LEAVE,91005,false),resultRef,List.of(91004L));
            assertEquals(true,refs.detail(applicant,resultRef).get("resultOnly"));
            assertThrows(ManagementException.class,()->refs.detail(manager,resultRef));
            assertThrows(ManagementException.class,()->refs.decide(applicant,resultRef,new Decision(true,"",0,"REJECTED")));
            notifications.configure(manager, false);
            notifications.deliver(event);
            org.mockito.Mockito.verify(sender, org.mockito.Mockito.times(2)).send(event,node,ref,List.of(91002L));
        });
    }

    @Test
    void salesReferenceRejectsOldRevisionEvenIfStatusReturnsToPending() {
        scenario(() -> {
            var users=new UserAccountRepository(db,"XINHE");
            var refs=new ApprovalReferences(db,users,center,null);
            var manager=users.toManagementUser(users.findById(91002),91102L);
            var event=new ApprovalReminder(91102,Kind.SALES,91005,"PENDING_APPROVAL",ApprovalReminder.Trigger.AUTOMATIC);
            var first=refs.issue(event);
            assertNotNull(refs.detail(manager,first).get("data"));
            db.update("UPDATE crm_sales_order SET version=2 WHERE company_id=91102 AND id=91005");
            assertThrows(ManagementException.class,()->refs.detail(manager,first));
            assertThrows(ManagementException.class,()->refs.decide(manager,first,new Decision(false,"退回",2,"PENDING_APPROVAL")));
            var second=refs.issue(new ApprovalReminder(91102,Kind.SALES,91005,"PENDING_APPROVAL",ApprovalReminder.Trigger.AUTOMATIC,2));
            assertNotEquals(first,second);
            refs.decide(manager,second,new Decision(false,"退回",2,"PENDING_APPROVAL"));
            assertThrows(ManagementException.class,()->refs.detail(manager,second));
        });
    }

    @Test
    void batchUsesBoundIdentitiesAndSharedLinkAndSkipsUnboundAccounts() {
        scenario(() -> {
            db.update("""
                INSERT INTO sys_feishu_identity(tenant_key,feishu_user_id,feishu_name,user_id,identity_group)
                VALUES ('tenant','f-manager','经理',91001,91001),('tenant','f-other','主管',91003,91003)
                """);
            var client=org.mockito.Mockito.mock(FeishuBotClient.class);
            var sender=new FeishuApprovalSender(db,client,java.net.URI.create("https://nexus.test/login"),"tenant","app",true);
            var e=new ApprovalReminder(91102,Kind.LEAVE,91005,"PENDING_FINAL",ApprovalReminder.Trigger.AUTOMATIC);
            var n=new ApprovalReferences.Node(91004,"PENDING_FINAL",91002L,0,null,"2026-12-01 10:00",null,false,null);
            org.mockito.Mockito.when(client.send(org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyList(),org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(Set.of("f-other"));
            sender.send(e,n,"shared-ref",List.of(91001L,91002L,91003L,91004L));
            var card=org.mockito.ArgumentCaptor.forClass(Object.class);
            org.mockito.Mockito.verify(client).send(org.mockito.ArgumentMatchers.eq("shared-ref"),org.mockito.ArgumentMatchers.eq("user_id"),
                org.mockito.ArgumentMatchers.eq(List.of("f-manager","f-other")),card.capture(),org.mockito.ArgumentMatchers.anyString());
            assertTrue(card.getValue().toString().contains("https://nexus.test/a/shared-ref"));
            assertTrue(card.getValue().toString().contains("终审"));
            assertEquals(List.of("SENT","SENT","INVALID","UNBOUND"),db.queryForList(
                "SELECT status FROM approval_reminder_delivery WHERE company_id=91102 ORDER BY recipient",String.class));
            var users = new UserAccountRepository(db, "XINHE");
            var refs = new ApprovalReferences(db, users, center, null);
            var reminders = new ApprovalReminderService(db,users,center,ignored -> {},sender,refs);
            assertEquals(4, ((List<?>) reminders.history(login,91102L,Kind.LEAVE,91005).get("records")).size());
            assertThrows(ManagementException.class, () -> reminders.history(login,91103L,Kind.LEAVE,91005));
            assertThrows(ManagementException.class, () -> reminders.history(users.toManagementUser(users.findById(91003),91103L),91102L,Kind.LEAVE,91005));
            sender.send(e,n,"unbound-ref",List.of(91004L));
            org.mockito.Mockito.verifyNoMoreInteractions(client);
        });
    }

    @Test
    void reviewerCardsUseDocumentTotalsForAutomaticAndNudgeMessagesOnly() {
        scenario(() -> {
            db.update("""
                    INSERT INTO sys_feishu_identity(tenant_key,feishu_user_id,feishu_name,user_id,identity_group)
                    VALUES ('tenant','f-manager','经理',91001,91001),('tenant','f-owner','申请人',91004,91004)
                    """);
            db.update("UPDATE sys_company SET approval_feishu_reminders=1 WHERE id IN (91101,91102)");
            db.update("UPDATE oa_expense_claim SET total_amount=12345.60,approval_round=1 WHERE id=91005");
            db.update("UPDATE crm_sales_order SET total_amount=9007199254740993.01 WHERE id=91005");
            db.update("""
                    INSERT INTO erp_sales_order(id,company_id,application_no,customer_name,status,
                            total_amount,approver_user_id,created_by,updated_by)
                    VALUES (91005,91102,'AC-ERP','客户','PENDING_APPROVAL',0,91002,91004,91004)
                    """);
            var client = org.mockito.Mockito.mock(FeishuBotClient.class);
            var sender = new FeishuApprovalSender(db,client,java.net.URI.create("https://nexus.test/"),"tenant","app",true);
            var users = new UserAccountRepository(db,"XINHE");
            var refs = new ApprovalReferences(db,users,center,null);
            var reminders = new ApprovalReminderService(db,users,center,ignored -> {},sender,refs);
            var automatic = ApprovalReminder.Trigger.AUTOMATIC;
            var nudge = ApprovalReminder.Trigger.NUDGE;
            reminders.deliver(new ApprovalReminder(91101,Kind.EXPENSE,91005,"PENDING",automatic,1));
            db.update("UPDATE oa_expense_claim SET status='REVIEWING',current_reviewer_id=NULL WHERE id=91005");
            db.update("UPDATE sys_user_company SET is_company_admin=1 WHERE company_id=91101 AND user_id=91001");
            reminders.deliver(new ApprovalReminder(91101,Kind.EXPENSE,91005,"REVIEWING",nudge,1));
            reminders.deliver(new ApprovalReminder(91102,Kind.SALES,91005,"PENDING_APPROVAL",nudge));
            reminders.deliver(new ApprovalReminder(91102,Kind.ERP,91005,"PENDING_APPROVAL",automatic));
            reminders.deliver(new ApprovalReminder(91102,Kind.LEAVE,91005,"PENDING_FINAL",automatic));
            db.update("UPDATE crm_sales_order SET approval_status='APPROVED',version=1 WHERE id=91005");
            reminders.deliver(new ApprovalReminder(91102,Kind.SALES,91005,"APPROVED",ApprovalReminder.Trigger.RESULT,1));

            var cards = org.mockito.ArgumentCaptor.forClass(Object.class);
            org.mockito.Mockito.verify(client,org.mockito.Mockito.times(6)).send(
                    org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.eq("user_id"),
                    org.mockito.ArgumentMatchers.anyList(),cards.capture(),org.mockito.ArgumentMatchers.anyString());
            var fields = cards.getAllValues().stream().map(card -> {
                var body = (Map<?,?>) ((Map<?,?>) card).get("body");
                var elements = (List<?>) body.get("elements");
                return (String) ((Map<?,?>) elements.get(1)).get("content");
            }).toList();
            assertTrue(fields.get(0).contains("**总金额**　¥12,345.60"));
            assertTrue(fields.get(1).contains("**总金额**　¥12,345.60"));
            assertTrue(fields.get(2).contains("**总金额**　¥9,007,199,254,740,993.01"));
            assertTrue(fields.get(3).contains("**总金额**　¥0.00"));
            assertFalse(fields.get(4).contains("总金额"));
            assertFalse(fields.get(5).contains("总金额"));
        });
    }

    @Test
    void departmentRemindersReachOnlyEligibleReviewersAndStopAfterOneActs() {
        scenario(() -> {
            db.update("UPDATE sys_company SET approval_feishu_reminders=1 WHERE id=91102");
            db.update("INSERT INTO sys_user_company(user_id,company_id,is_company_admin) VALUES (91003,91102,0)");
            db.update("""
                    INSERT INTO sys_org_unit(id,company_id,org_code,org_name,org_path,org_level)
                    VALUES (91105,91102,'OR_SIGN','销售部','/91105/',1)
                    """);
            db.update("""
                    INSERT INTO sys_position(id,company_id,org_unit_id,position_code,position_name)
                    VALUES (91105,91102,91105,'LEAD','总监'),(91106,91102,91105,'VICE','副总监'),
                           (91107,91102,91105,'EMP','员工')
                    """);
            db.update("INSERT INTO sys_org_manager_position(company_id,org_unit_id,position_id) VALUES (91102,91105,91105),(91102,91105,91106)");
            db.update("INSERT INTO sys_user_position(company_id,user_id,position_id) VALUES (91102,91002,91105),(91102,91003,91106),(91102,91004,91107)");
            String permission = "oa:attendance:correction:review";
            db.update("INSERT INTO sys_user_permission(company_id,user_id,permission_id) SELECT 91102,91003,id FROM sys_permission WHERE permission_code=?",permission);
            var candidates = OrganizationApprovers.nearestAll(db,91102,91004,permission);
            assertEquals(2,candidates.size());
            OrganizationApprovers.snapshot(db,91102,"CORRECTION",91005,91004,candidates,permission);
            var users = new UserAccountRepository(db,"XINHE");
            var refs = new ApprovalReferences(db,users,center,null);
            var sender = org.mockito.Mockito.mock(FeishuApprovalSender.class);
            var reminders = new ApprovalReminderService(db,users,center,ignored -> {},sender,refs);
            var event = new ApprovalReminder(91102,Kind.CORRECTION,91005,"PENDING",ApprovalReminder.Trigger.AUTOMATIC);
            reminders.deliver(event);
            org.mockito.Mockito.verify(sender).send(org.mockito.Mockito.eq(event),org.mockito.Mockito.any(),
                    org.mockito.Mockito.anyString(),org.mockito.Mockito.argThat(list -> list.size()==2 && list.containsAll(List.of(91002L,91003L))));
            db.update("DELETE FROM sys_user_permission WHERE company_id=91102 AND user_id=91003");
            reminders.deliver(event);
            org.mockito.Mockito.verify(sender).send(org.mockito.Mockito.eq(event),org.mockito.Mockito.any(),
                    org.mockito.Mockito.anyString(),org.mockito.Mockito.eq(List.of(91002L)));
            center.decide(login,91102,91002,Kind.CORRECTION,91005,new Decision(false,"需补充说明",null,"PENDING"));
            reminders.deliver(event);
            org.mockito.Mockito.verifyNoMoreInteractions(sender);
            assertThrows(ManagementException.class,() -> center.detail(login,91102,91002,Kind.CORRECTION,91005));
        });
    }

    @Test
    void mockFailureAndUncertainTransportStayDistinctAcrossNudges() {
        scenario(() -> {
            db.update("""
                    INSERT INTO sys_feishu_identity(tenant_key,feishu_user_id,feishu_name,user_id,identity_group)
                    VALUES ('tenant','f-manager','经理',91001,91001)
                    """);
            var client = org.mockito.Mockito.mock(FeishuBotClient.class);
            var origin = java.net.URI.create("https://nexus.test/");
            var node = new ApprovalReferences.Node(91004,"PENDING_FINAL",91002L,0,null,null,null,false,null);
            var event = new ApprovalReminder(91102,Kind.LEAVE,91005,"PENDING_FINAL",ApprovalReminder.Trigger.NUDGE);
            new FeishuApprovalSender(db,client,origin,"tenant","app",false)
                .send(event,node,"sample",List.of(91002L));
            org.mockito.Mockito.verifyNoInteractions(client);
            var live = new FeishuApprovalSender(db,client,origin,"tenant","app",true);
            org.mockito.Mockito.when(client.send(org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.anyList(),org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.anyString()))
                .thenThrow(new FeishuBotClient.Unconfirmed("timeout"))
                .thenThrow(new IllegalStateException("rejected"));
            live.send(event,node,"sample",List.of(91002L));
            live.send(event,node,"sample",List.of(91002L));
            assertEquals(List.of("MOCK","UNKNOWN","FAILED"),db.queryForList(
                "SELECT status FROM approval_reminder_delivery WHERE company_id=91102 ORDER BY id",String.class));
            assertEquals(3,db.queryForObject(
                "SELECT COUNT(DISTINCT attempt) FROM approval_reminder_delivery WHERE company_id=91102",Integer.class));
        });
    }

    @Test
    void listsSixKindsWithIndependentRolesStablePaginationAndFilters() {
        scenario(() -> {
            db.update("""
                    INSERT INTO erp_sales_order(id,company_id,application_no,customer_name,status,approver_user_id,created_by,updated_by)
                    VALUES(91005,91102,'ERP-AC-1','测试客户','PENDING_APPROVAL',91002,91004,91004)
                    """);
            assertEquals(6L, list().get("total"));
            assertEquals(2, ((List<?>) list().get("companies")).size());
            var rows = (List<?>) list().get("items");
            assertEquals(6, rows.size());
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
