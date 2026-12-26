package com.xinhe.nexus.management.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.CrmService.DailyPlanItemInput;
import com.xinhe.nexus.management.service.CrmService.PlanPeriod;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named = "XINHE_LEAVE_TEST_JDBC_URL", matches = ".+")
class CrmDailyPlanItemMySqlTest {
    private static final long COMPANY = 39000;
    private static final ManagementUser OWNER = actor(39001);
    private static final ManagementUser COLLABORATOR = actor(39002);
    private static final ManagementUser OTHER = actor(39003);
    private static JdbcTemplate db;
    private static TransactionTemplate transaction;
    private static CrmService service;

    @BeforeAll
    static void migrate() {
        var source = new DriverManagerDataSource(System.getenv("XINHE_LEAVE_TEST_JDBC_URL"),
                System.getenv("XINHE_LEAVE_TEST_DB_USER"), System.getenv("XINHE_LEAVE_TEST_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db = new JdbcTemplate(source);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        service = new CrmService(db, "/tmp/xinhe-crm-plan-tests");
    }

    @Test
    void appendsAndEditsIndividuallyWhilePreservingCollaborationAndCompletion() {
        transaction.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            seed();
            db.update("""
                    INSERT INTO crm_customer(id,company_id,customer_no,customer_name,owner_user_id,created_by,updated_by)
                    VALUES(39080,?,'PLAN-CUSTOMER','验收客户',?,?,?)
                    """, COMPANY, OWNER.id(), OWNER.id(), OWNER.id());
            long first = id(service.addDailyPlanItem(OWNER,
                    new DailyPlanItemInput("第一次联系", "CRITICAL", null, 39080L, COLLABORATOR.id(), null, null, null, null)));
            long second = id(service.addDailyPlanItem(OWNER, input("再次联系", "IMPORTANT", "<p>周五回访</p>", null, null)));
            assertEquals(2, rows(OWNER).size());
            assertEquals(1L, db.queryForObject("SELECT COUNT(*) FROM crm_daily_plan WHERE company_id=? AND owner_user_id=?",
                    Long.class, COMPANY, OWNER.id()));
            assertEquals("", service.dailyPlanItem(OWNER, first).get("contentHtml"));
            assertTrue((Boolean) service.dailyPlanItem(OWNER, first).get("canEdit"));
            assertFalse((Boolean) service.dailyPlanItem(COLLABORATOR, first).get("canEdit"));
            assertEquals(1, rows(COLLABORATOR).size());
            var ownerCard = (Map<?, ?>) rows(OWNER).getFirst();
            assertEquals("验收客户", ownerCard.get("customerName"));
            assertEquals(COLLABORATOR.name(), ownerCard.get("collaboratorName"));
            assertEquals(true, ownerCard.get("canComplete"));
            var collaboratorCard = (Map<?, ?>) rows(COLLABORATOR).getFirst();
            assertEquals(OWNER.name(), collaboratorCard.get("ownerName"));
            assertNull(collaboratorCard.get("customerName"));
            assertEquals(false, collaboratorCard.get("canEdit"));
            assertEquals(false, collaboratorCard.get("canComplete"));
            assertEquals(HttpStatus.NOT_FOUND, assertThrows(ManagementException.class, () ->
                    service.dailyPlanItem(OTHER, first)).status());
            assertEquals(HttpStatus.FORBIDDEN, assertThrows(ManagementException.class, () ->
                    service.updateDailyPlanItem(COLLABORATOR, first, input("无权修改", null, null, null, 0))).status());

            service.completeItem(OWNER, first, true);
            service.updateDailyPlanItem(OWNER, first, input("确认排期", "URGENT", null, COLLABORATOR.id(), 1));
            var updated = service.dailyPlanItem(OWNER, first);
            assertEquals("确认排期", updated.get("name"));
            assertEquals("URGENT", updated.get("priority"));
            assertEquals(true, updated.get("completed"));
            assertEquals("<p>周五回访</p>", service.dailyPlanItem(OWNER, second).get("contentHtml"));
            var date = today();
            var firstPage = (List<?>) service.dailyPlanItems(OWNER, date.getYear(), date.getMonthValue(), 1, 1, OWNER.id()).get("items");
            assertEquals(1, firstPage.size());
            assertEquals(2L, ((Number) ((Map<?, ?>) firstPage.getFirst()).get("dayTotal")).longValue());
            assertEquals(HttpStatus.CONFLICT, assertThrows(ManagementException.class, () ->
                    service.updateDailyPlanItem(OWNER, first, input("过期版本", null, null, null, 1))).status());
            service.deleteDailyPlanItem(OWNER, first, 2);
            assertEquals(1, rows(OWNER).size());
            assertTrue(rows(COLLABORATOR).isEmpty());
        });
    }

    @Test
    void assignmentsShareOneItemAndOnlyTheAssignerMayEdit() {
        transaction.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            seed();
            db.update("""
                    INSERT INTO sys_org_unit(id,company_id,parent_id,org_code,org_name,org_path,org_level,manager_user_id)
                    VALUES (39010,?,NULL,'PLAN_ROOT','管理部门','/39010/',1,?),
                           (39011,?,39010,'PLAN_TEAM','下级部门','/39010/39011/',2,NULL),
                           (39012,?,NULL,'PLAN_OTHER','其他部门','/39012/',1,NULL)
                    """, COMPANY, OWNER.id(), COMPANY, COMPANY);
            db.update("""
                    INSERT INTO sys_position(id,company_id,org_unit_id,position_code,position_name)
                    VALUES (39020,?,39011,'PLAN_TEAM_STAFF','下级员工'),
                           (39021,?,39012,'PLAN_OTHER_STAFF','其他部门员工')
                    """, COMPANY, COMPANY);
            db.update("""
                    INSERT INTO sys_user_position(company_id,user_id,position_id)
                    VALUES (?,39002,39020),(?,39003,39021)
                    """, COMPANY, COMPANY);
            var recipient = new ManagementUser(COLLABORATOR.id(), COMPANY, "计划公司", COLLABORATOR.username(), COLLABORATOR.name(),
                    List.of("COMPANY_USER"), List.of("crm:plan:view"), false, 1L);

            assertEquals(true, service.dailyPlanAssignmentOptions(OWNER).get("canAssign"));
            assertEquals(1, ((List<?>) service.dailyPlanAssignmentOptions(OWNER).get("employees")).size());
            assertEquals(false, service.dailyPlanAssignmentOptions(recipient).get("canAssign"));
            assertEquals(HttpStatus.FORBIDDEN, assertThrows(ManagementException.class,
                    () -> service.addDailyPlanItem(OWNER, assignment(OTHER.id()))).status());
            assertEquals(HttpStatus.FORBIDDEN, assertThrows(ManagementException.class,
                    () -> service.addDailyPlanItem(OTHER, assignment(COLLABORATOR.id()))).status());
            assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ManagementException.class,
                    () -> service.addDailyPlanItem(OWNER, assignment(null))).status());

            long id = id(service.addDailyPlanItem(OWNER, assignment(COLLABORATOR.id())));
            assertEquals(1L, db.queryForObject("SELECT COUNT(*) FROM crm_daily_plan_item WHERE company_id=?", Long.class, COMPANY));
            var date = today();
            assertEquals(0L, service.planItems(PlanPeriod.DAILY,OWNER,date.getYear(),date.getMonthValue(),
                    1,20,OWNER.id(),null,null,true).get("total"));
            assertEquals(1L, service.planItems(PlanPeriod.DAILY,OWNER,date.getYear(),date.getMonthValue(),
                    1,20,recipient.id(),null,null,true).get("total"));
            assertTrue(service.planOwners(OWNER, PlanPeriod.DAILY).stream()
                    .anyMatch(row -> ((Number)row.get("id")).longValue() == recipient.id()));
            assertTrue(service.planOwners(OTHER, PlanPeriod.DAILY).isEmpty());
            for (var actor : List.of(OWNER, recipient)) {
                var results = service.dailyPlanItems(actor, date.getYear(), date.getMonthValue(), 1, 20, actor.id());
                assertEquals(1L, results.get("total"));
                var card = (Map<?, ?>) ((List<?>) results.get("items")).getFirst();
                assertEquals(id, ((Number) card.get("id")).longValue());
                assertEquals(OWNER.name(), card.get("assignerName"));
                assertEquals(recipient.name(), card.get("ownerName"));
                assertEquals(true, card.get("canComplete"));
                assertEquals(actor.id() == OWNER.id(), card.get("canEdit"));
            }
            assertEquals(HttpStatus.NOT_FOUND, assertThrows(ManagementException.class,
                    () -> service.completeItem(OTHER, id, true)).status());
            assertEquals(HttpStatus.FORBIDDEN, assertThrows(ManagementException.class,
                    () -> service.updateDailyPlanItem(COLLABORATOR, id, input("不能编辑", null, null, null, 0))).status());
            assertEquals(HttpStatus.FORBIDDEN, assertThrows(ManagementException.class,
                    () -> service.deleteDailyPlanItem(COLLABORATOR, id, 0)).status());
            service.completeItem(recipient, id, true);
            assertTrue((Boolean) service.dailyPlanItem(OWNER, id).get("completed"));
            service.completeItem(OWNER, id, false);
            assertFalse((Boolean) service.dailyPlanItem(recipient, id).get("completed"));
            service.updateDailyPlanItem(OWNER, id, input("调整说明", null, null, null, 2));
            assertEquals("调整说明", service.dailyPlanItem(recipient, id).get("name"));
            assertEquals(OWNER.name(), service.dailyPlanItem(recipient, id).get("assignerName"));
            db.update("UPDATE crm_daily_plan SET plan_date=? WHERE company_id=? AND owner_user_id=?", date.minusDays(1), COMPANY, OWNER.id());
            service.completeItem(recipient, id, true);
            assertTrue((Boolean) service.dailyPlanItem(OWNER, id).get("completed"));
            assertTrue((Boolean) service.dailyPlanItem(OWNER, id).get("canEdit"));
            assertEquals(date.toString(), service.dailyPlanItem(recipient, id).get("displayDate"));
            assertFalse((Boolean) serviceAt(date.plusDays(1)).dailyPlanItem(OWNER, id).get("canEdit"));
        });
    }

    private static DailyPlanItemInput assignment(Long assignee) {
        return new DailyPlanItemInput("下级跟进计划", "IMPORTANT", null, null, null, null, null, assignee, true);
    }

    @Test
    void departmentManagerWithPlanViewCanReadNewDailyAndWeeklyPlansInTheirDepartment() {
        transaction.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            seed();
            db.update("""
                    INSERT INTO sys_org_unit(id,company_id,org_code,org_name,org_path,org_level)
                    VALUES (39010,?,'PLAN_TEAM','计划部门','/39010/',1),
                           (39011,?,'PLAN_OTHER','其他部门','/39011/',1)
                    """, COMPANY, COMPANY);
            db.update("""
                    INSERT INTO sys_position(id,company_id,org_unit_id,position_code,position_name)
                    VALUES (39020,?,39010,'PLAN_MANAGER','部门负责人'),
                           (39021,?,39010,'PLAN_STAFF','部门员工'),
                           (39022,?,39011,'PLAN_OTHER_STAFF','其他部门员工')
                    """, COMPANY, COMPANY, COMPANY);
            db.update("UPDATE sys_org_unit SET manager_position_id=39020 WHERE company_id=? AND id=39010", COMPANY);
            db.update("""
                    INSERT INTO sys_user_position(company_id,user_id,position_id)
                    VALUES (?,39003,39020),(?,39001,39021),(?,39002,39022)
                    """, COMPANY, COMPANY, COMPANY);
            var current = serviceAt(LocalDate.of(2026, 12, 10));
            for (var period : PlanPeriod.values()) {
                long memberPlanId = id(current.addPlanItem(period, OWNER,
                        input("部门成员计划", null, "<p>成员计划正文</p>", null, null)));
                long otherPlanId = id(current.addPlanItem(period, COLLABORATOR,
                        input("其他部门计划", null, null, null, null)));

                var list = current.planItems(period, OTHER, 2026, 12, 1, 20, OWNER.id());
                assertEquals(1L, list.get("total"));
                assertEquals(1L, current.planItems(period, OTHER, 2026, 12, 1, 20, null).get("total"));
                var detail = current.planItem(period, OTHER, memberPlanId);
                assertEquals("<p>成员计划正文</p>", detail.get("contentHtml"));
                assertEquals(false, detail.get("canEdit"));
                assertEquals(false, detail.get("canDelete"));
                assertEquals(false, detail.get("canComplete"));
                assertEquals(HttpStatus.NOT_FOUND, assertThrows(ManagementException.class,
                        () -> current.planItem(period, OTHER, otherPlanId)).status());
                assertEquals(HttpStatus.NOT_FOUND, assertThrows(ManagementException.class,
                        () -> current.planItem(period, COLLABORATOR, memberPlanId)).status());
            }
        });
    }

    @Test
    void managerSeesScopedOwnersAndItemsAreSortedBeforePagination() {
        transaction.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            seed();
            var manager = new ManagementUser(OTHER.id(), COMPANY, "计划公司", OTHER.username(), OTHER.name(),
                    List.of("COMPANY_USER"), List.of("crm:plan:view", "crm:plan:team-view"), false, 1L);
            db.update("""
                    INSERT INTO sys_org_unit(id,company_id,parent_id,org_code,org_name,org_path,org_level,manager_user_id)
                    VALUES (39010,?,NULL,'PLAN_ROOT','管理部门','/39010/',1,?),
                           (39011,?,39010,'PLAN_TEAM','下级部门','/39010/39011/',2,NULL),
                           (39012,?,NULL,'PLAN_OTHER','其他部门','/39012/',1,NULL)
                    """, COMPANY, manager.id(), COMPANY, COMPANY);
            db.update("""
                    INSERT INTO crm_daily_plan(id,company_id,owner_user_id,owner_org_id,plan_date,created_by,updated_by)
                    VALUES (39020,?,39001,39011,'2026-12-02',39001,39001),
                           (39021,?,39001,39011,'2026-12-01',39001,39001),
                           (39022,?,39002,39012,'2026-12-02',39002,39002)
                    """, COMPANY, COMPANY, COMPANY);
            db.update("""
                    INSERT INTO crm_daily_plan_item(company_id,daily_plan_id,plan_name,priority,is_completed,content_html,content_text,sort_order,created_by)
                    VALUES (?,39020,'已完成重要紧急','CRITICAL',1,'','',0,39001),
                           (?,39020,'待办未设级别',NULL,0,'','',1,39001),
                           (?,39020,'待办紧急','URGENT',0,'','',2,39001),
                           (?,39020,'待办重要','IMPORTANT',0,'','',3,39001),
                           (?,39020,'待办重要紧急','CRITICAL',0,'','',4,39001),
                           (?,39020,'待办常规','ROUTINE',0,'','',5,39001),
                           (?,39021,'前一天的待办','CRITICAL',0,'','',0,39001),
                           (?,39022,'其他部门待办','CRITICAL',0,'','',0,39002)
                    """, COMPANY, COMPANY, COMPANY, COMPANY, COMPANY, COMPANY, COMPANY, COMPANY);
            var historicalService = serviceAt(LocalDate.of(2027, 1, 1));
            var firstPage = historicalService.dailyPlanItems(manager, 2026, 12, 1, 4, null);
            assertEquals(7L, firstPage.get("total"));
            var cards = (List<?>) firstPage.get("items");
            assertEquals(List.of("待办重要紧急", "待办重要", "待办紧急", "待办常规"),
                    cards.stream().map(row -> ((Map<?, ?>) row).get("name")).toList());
            var card = (Map<?, ?>) cards.getFirst();
            assertEquals(OWNER.name(), card.get("ownerName"));
            assertEquals(false, card.get("canEdit"));
            assertEquals(false, card.get("canComplete"));
            var secondPage = (List<?>) historicalService.dailyPlanItems(manager, 2026, 12, 2, 4, OWNER.id()).get("items");
            assertEquals(List.of("待办未设级别", "已完成重要紧急", "前一天的待办"),
                    secondPage.stream().map(row -> ((Map<?, ?>) row).get("name")).toList());
            assertEquals(0L, historicalService.dailyPlanItems(manager, 2026, 12, 1, 20, COLLABORATOR.id()).get("total"));
        });
    }

    @Test
    void keepsLegacyItemsReadableAndRejectsMissingNamesAndUnknownPriority() {
        transaction.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            seed();
            assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ManagementException.class, () ->
                    service.addDailyPlanItem(OWNER, input("  ", null, null, null, null))).status());
            assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ManagementException.class, () ->
                    service.addDailyPlanItem(OWNER, input("跟进", "UNKNOWN", null, null, null))).status());
            db.update("""
                    INSERT INTO crm_daily_plan(id, company_id,owner_user_id,plan_date,created_by,updated_by)
                    VALUES(39090,?,?,?,?,?)
                    """, COMPANY, OWNER.id(), today().minusDays(1), OWNER.id(), OWNER.id());
            db.update("""
                    INSERT INTO crm_daily_plan_item(id,company_id,daily_plan_id,content_html,content_text,created_by)
                    VALUES(39091,?,39090,'<p>原有计划内容</p>','原有计划内容',?)
                    """, COMPANY, OWNER.id());
            var legacy = service.dailyPlanItem(OWNER, 39091);
            assertEquals("原有计划内容", legacy.get("name"));
            assertNull(legacy.get("priority"));
            assertTrue((Boolean) legacy.get("canEdit"));
            assertEquals(today().minusDays(1).toString(), legacy.get("sourceDate"));
            assertEquals(today().toString(), legacy.get("displayDate"));
        });
    }

    @Test
    void carriesOpenItemsAcrossMonthsWithoutCreatingOrDuplicatingRows() {
        transaction.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            seed();
            var firstDay = LocalDate.of(2027, 1, 1);
            var rollover = serviceAt(firstDay);
            db.update("UPDATE crm_daily_plan_carryover_policy SET start_date='2026-12-30' WHERE id=1");
            db.update("""
                    INSERT INTO crm_daily_plan(id,company_id,owner_user_id,plan_date,created_by,updated_by)
                    VALUES (39100,?,39001,'2026-12-27',39001,39001),
                           (39101,?,39001,'2026-12-29',39001,39001),
                           (39102,?,39001,'2026-12-31',39001,39001)
                    """, COMPANY, COMPANY, COMPANY);
            db.update("""
                    INSERT INTO crm_daily_plan_item(id,company_id,daily_plan_id,plan_name,priority,is_completed,completed_at,
                        content_html,content_text,created_by)
                    VALUES (39110,?,39100,'早期积压','CRITICAL',0,NULL,'','',39001),
                           (39111,?,39101,'上线前的最近待办','IMPORTANT',0,NULL,'','',39001),
                           (39112,?,39102,'跨月待办','CRITICAL',0,NULL,'','',39001),
                           (39113,?,39102,'昨天已完成','CRITICAL',1,'2026-12-31 23:59:59','','',39001)
                    """, COMPANY, COMPANY, COMPANY, COMPANY);

            for (int visit = 0; visit < 2; visit++) {
                var result = rollover.dailyPlanItems(OWNER, 2027, 1, 1, 20, OWNER.id());
                assertEquals(2L, result.get("total"));
                var cards = (List<?>) result.get("items");
                assertEquals(List.of(39112L, 39111L), cards.stream().map(card -> ((Number) ((Map<?, ?>) card).get("id")).longValue()).toList());
                assertEquals("2026-12-31", ((Map<?, ?>) cards.getFirst()).get("sourceDate"));
                assertEquals("2027-01-01", ((Map<?, ?>) cards.getFirst()).get("displayDate"));
                assertEquals(true, ((Map<?, ?>) cards.getFirst()).get("canComplete"));
            }
            assertEquals(3L, db.queryForObject("SELECT COUNT(*) FROM crm_daily_plan WHERE company_id=?", Long.class, COMPANY));
            assertEquals(4L, db.queryForObject("SELECT COUNT(*) FROM crm_daily_plan_item WHERE company_id=?", Long.class, COMPANY));
            assertFalse((Boolean) rollover.dailyPlanItem(OWNER, 39110).get("canEdit"));

            rollover.completeItem(OWNER, 39112, true);
            rollover.updateDailyPlanItem(OWNER, 39112, input("当日处理的跨月待办", "CRITICAL", null, null, 1));
            var firstPage = rollover.dailyPlanItems(OWNER, 2027, 1, 1, 1, null);
            var completedPage = rollover.dailyPlanItems(OWNER, 2027, 1, 2, 1, null);
            assertEquals(2L, firstPage.get("total"));
            var completed = (Map<?, ?>) ((List<?>) completedPage.get("items")).getFirst();
            assertEquals(39112L, ((Number) completed.get("id")).longValue());
            assertEquals("2027-01-01", completed.get("displayDate"));
            assertEquals(1L, ((Number) completed.get("dayCompleted")).longValue());
            assertEquals(2L, ((Number) completed.get("dayTotal")).longValue());
            assertEquals(LocalDateTime.of(2027, 1, 1, 0, 5), db.queryForObject(
                    "SELECT completed_at FROM crm_daily_plan_item WHERE id=39112", LocalDateTime.class));

            rollover.completeItem(OWNER, 39112, false);
            assertEquals(false, rollover.dailyPlanItem(OWNER, 39112).get("completed"));
            assertEquals("2027-01-02", serviceAt(firstDay.plusDays(1)).dailyPlanItem(OWNER, 39112).get("displayDate"));
            rollover.completeItem(OWNER, 39112, true);
            assertEquals(1L, serviceAt(firstDay.plusDays(1)).dailyPlanItems(OWNER, 2027, 1, 1, 20, null).get("total"));
            assertEquals(4L, rollover.dailyPlanItems(OWNER, 2026, 12, 1, 20, null).get("total"));

            long newItemId = id(rollover.addDailyPlanItem(OWNER, input("当天新建", "ROUTINE", null, null, null)));
            assertEquals("2027-01-01", rollover.dailyPlanItem(OWNER, newItemId).get("sourceDate"));
            assertEquals("2027-01-02", serviceAt(firstDay.plusDays(1)).dailyPlanItem(OWNER, newItemId).get("displayDate"));
        });
    }

    @Test
    void weeklyItemsShareAssignmentsAndCarryOverOnMondayAcrossMonths() {
        transaction.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            seed();
            var weekly = PlanPeriod.WEEKLY;
            db.update("UPDATE crm_daily_plan_carryover_policy SET start_date='2026-12-21' WHERE id=2");
            db.update("""
                    INSERT INTO sys_org_unit(id,company_id,org_code,org_name,org_path,org_level,manager_user_id)
                    VALUES (39010,?,'PLAN_WEEKLY','计划部门','/39010/',1,?)
                    """, COMPANY, OWNER.id());
            db.update("""
                    INSERT INTO sys_position(id,company_id,org_unit_id,position_code,position_name)
                    VALUES (39020,?,39010,'PLAN_WEEKLY_STAFF','部门员工')
                    """, COMPANY);
            db.update("INSERT INTO sys_user_position(company_id,user_id,position_id) VALUES (?,39002,39020)", COMPANY);
            var lastWeek = serviceAt(LocalDate.of(2026, 12, 24));
            var legacyWeek = serviceAt(LocalDate.of(2026, 12, 17));
            long legacyId = legacyWeek.createWeeklyPlan(OWNER, new CrmService.PlanInput(
                    List.of(new CrmService.PlanItem(null, "<p>旧版周计划</p>", null, null, null))));
            long assigned = id(lastWeek.addPlanItem(weekly, OWNER, assignment(COLLABORATOR.id())));
            long ordinary = id(lastWeek.addPlanItem(weekly, OWNER, input("未完成周计划", "CRITICAL", null, null, null)));
            lastWeek.addDailyPlanItem(OWNER, input("不同周期的每日计划", "CRITICAL", null, null, null));
            assertEquals("2026-12-21", lastWeek.planItem(weekly, OWNER, assigned).get("sourceDate"));
            assertEquals(3L, lastWeek.planItems(weekly, OWNER, 2026, 12, 1, 20, null).get("total"));
            // 截止周日晚，已完成的计划仍归本周。
            serviceAt(LocalDate.of(2026, 12, 27)).completePlanItem(weekly, OWNER, ordinary, true);

            var current = serviceAt(LocalDate.of(2027, 1, 1));
            assertEquals(1L,current.planItems(weekly,OWNER,2027,1,1,20,OWNER.id(),null,null,true).get("total"));
            assertEquals(1L,current.planItems(weekly,COLLABORATOR,2027,1,1,20,COLLABORATOR.id(),null,null,true).get("total"));
            for (int visit = 0; visit < 2; visit++) {
                for (var actor : List.of(OWNER, COLLABORATOR)) {
                    var page = current.planItems(weekly, actor, 2027, 1, 1, 20, actor.id());
                    assertEquals(actor == OWNER ? 2L : 1L, page.get("total"));
                    var item = (Map<?, ?>) ((List<?>) page.get("items")).getFirst();
                    assertEquals(assigned, ((Number) item.get("id")).longValue());
                    assertEquals("2026-12-28", item.get("displayDate"));
                    assertEquals(actor == OWNER, item.get("canEdit"));
                    assertEquals(true, item.get("canComplete"));
                    assertEquals(OWNER.name(), item.get("assignerName"));
                }
            }
            assertEquals(2L, db.queryForObject("SELECT COUNT(*) FROM crm_weekly_plan WHERE company_id=?", Long.class, COMPANY));
            assertEquals(3L, db.queryForObject("SELECT COUNT(*) FROM crm_weekly_plan_item WHERE company_id=?", Long.class, COMPANY));
            assertEquals(HttpStatus.FORBIDDEN, assertThrows(ManagementException.class,
                    () -> current.updatePlanItem(weekly, COLLABORATOR, assigned, input("无权修改", null, null, null, 0))).status());
            current.completePlanItem(weekly, COLLABORATOR, assigned, true);
            assertTrue((Boolean) current.planItem(weekly, OWNER, assigned).get("completed"));
            assertEquals("2026-12-28", current.planItem(weekly, OWNER, assigned).get("displayDate"));
            assertEquals("2026-12-21", serviceAt(LocalDate.of(2027, 1, 4)).planItem(weekly, OWNER, assigned).get("displayDate"));
            assertEquals(1L, serviceAt(LocalDate.of(2027, 1, 4)).planItems(weekly, OWNER, 2027, 1, 1, 20, null).get("total"));
            assertFalse(((List<?>) current.weeklyPlan(OWNER, legacyId).get("items")).isEmpty());
            long newItem = id(current.addPlanItem(weekly, OWNER, input("本周新建", "ROUTINE", null, null, null)));
            assertEquals("2026-12-28", current.planItem(weekly, OWNER, newItem).get("sourceDate"));
            long currentHeader = db.queryForObject("SELECT weekly_plan_id FROM crm_weekly_plan_item WHERE company_id=? AND id=?",
                    Long.class, COMPANY, newItem);
            assertEquals(HttpStatus.CONFLICT,
                    assertThrows(ManagementException.class, () -> current.deleteWeeklyPlan(OWNER, currentHeader)).status());
            current.deletePlanItem(weekly, OWNER, newItem, 0);
            assertEquals(HttpStatus.NOT_FOUND, assertThrows(ManagementException.class,
                    () -> current.planItem(weekly, OWNER, newItem)).status());
        });
    }

    private static CrmService serviceAt(LocalDate date) {
        var zone = ZoneId.of("Asia/Shanghai");
        return new CrmService(db, "/tmp/xinhe-crm-plan-tests", Clock.fixed(date.atTime(0, 5).atZone(zone).toInstant(), zone));
    }

    private static List<?> rows(ManagementUser user) {
        var date = today();
        return (List<?>) service.dailyPlanItems(user, date.getYear(), date.getMonthValue(), 1, 20, null).get("items");
    }

    private static LocalDate today() {
        return LocalDate.now(ZoneId.of("Asia/Shanghai"));
    }

    private static long id(Map<String, Object> response) {
        return ((Number) response.get("id")).longValue();
    }

    private static DailyPlanItemInput input(String name, String priority, String content, Long collaborator, Integer version) {
        return new DailyPlanItemInput(name, priority, content, null, collaborator, null, version, null, null);
    }

    private static void seed() {
        db.update("INSERT INTO sys_company(id,company_code,company_name) VALUES (?,'CRM_PLAN_TEST','计划公司')", COMPANY);
        for (var user : List.of(OWNER, COLLABORATOR, OTHER)) {
            db.update("INSERT INTO sys_user(id,username,password_hash,display_name) VALUES (?,?,'test',?)",
                    user.id(), user.username(), user.name());
            db.update("INSERT INTO sys_user_company(company_id,user_id) VALUES(?,?)", COMPANY, user.id());
        }
        db.update("""
                INSERT INTO sys_user_permission(company_id,user_id,permission_id)
                SELECT ?,?,id FROM sys_permission WHERE permission_code='crm:plan:view'
                """, COMPANY, COLLABORATOR.id());
    }

    private static ManagementUser actor(long id) {
        return new ManagementUser(id, COMPANY, "计划公司", "plan-" + id, "员工" + id,
                List.of("COMPANY_USER"), List.of("crm:plan:view", "crm:plan:create", "crm:plan:edit",
                "crm:plan:delete", "crm:plan:complete", "crm:customer:view"), false, 1L);
    }
}
