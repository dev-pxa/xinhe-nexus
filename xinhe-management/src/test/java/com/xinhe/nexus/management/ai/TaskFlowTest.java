package com.xinhe.nexus.management.ai;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.*;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.util.*;

class TaskFlowTest {
    private final LocalDate today = LocalDate.of(2026, 12, 31);
    private final BusinessTools tools =
            new BusinessTools(mock(CrmService.class), mock(ManagementSystemService.class));

    private ManagementUser user(String... permissions) {
        return new ManagementUser(
                9L, 3L, "广州分部", "test", "测试", List.of(), List.of(permissions), false, 1);
    }

    @Test
    void validateExactPlanAndAuthorizedFields() {
        var mapper = new ObjectMapper();
        var text = "明天去仓库，后天核对库存。";
        var allowed = Set.of("plan_create");
        var a = Map.of("operation", "plan_create", "source", "明天去仓库");
        var b = Map.of("operation", "plan_create", "source", "后天核对库存");
        var valid = mapper.valueToTree(Map.of("tasks", List.of(a, b)));
        assertEquals(2, CompositePlanner.parse(valid, text, allowed).size());
        assertTrue(CompositePlanner.parse(valid, text, Set.of("plan_list")).isEmpty());
        for (var parts :
                List.of(
                        List.of(a),
                        List.of(b, a),
                        List.of(a, a, b),
                        List.of(
                                a,
                                Map.of(
                                        "operation",
                                        "plan_create",
                                        "source",
                                        "后天核对库存",
                                        "id",
                                        "42")))) {
            assertTrue(
                    CompositePlanner.parse(
                                    mapper.valueToTree(Map.of("tasks", parts)), text, allowed)
                            .isEmpty());
        }
    }

    @Test
    void quotedPlansUseOnlyExplicitScope() {
        var text = "今天名字里有“仓库”的那些计划，都给我标成完成吧。";
        var args = new HashMap<>(Map.of("keyword", "仓", "completed", "true"));
        assertEquals("plan_adjust", TurnIntent.tool(text, null));
        WorkflowLanguage.normalize("plan_adjust", text, args, today);
        assertEquals(
                Map.of(
                        "sourceDay",
                        today.toString(),
                        "mode",
                        "finish",
                        "keyword",
                        "仓库",
                        "range",
                        "all"),
                args);
        assertNull(WorkflowLanguage.route(text + "不过先别动。"));
    }

    @Test
    void modelPartsMustMatchUserOrderAndPermission() {
        var mapper = new ObjectMapper();
        var allowed =
                new OperationRouter(
                        mapper,
                        mapper.valueToTree(tools.definitions(user("crm:plan:create"))),
                        null);
        var denied =
                new OperationRouter(
                        mapper, mapper.valueToTree(tools.definitions(user("crm:plan:view"))), null);
        var words = "今天清点，明天送货";
        var json =
                """
                {"operation":"multiple","parts":["今天清点","明天送货"]}
                """;
        assertEquals(2, allowed.planParts(json, words).size());
        assertTrue(denied.planParts(json, words).isEmpty());
        assertTrue(allowed.planParts(json, "明天送货，今天清点").isEmpty());
        assertTrue(allowed.planParts(json, "今天清点，明天送货先不安排").isEmpty());
        assertTrue(allowed.planParts(json.replace("送货", "签收"), words).isEmpty());
    }

    @Test
    void missingNameAndDuplicateFollowUpDoNotInventRecords() {
        var parts = List.of("新建客户", "安排明天回访", "再加到计划");
        var steps = TaskPlanner.customer(String.join("、", parts), parts, today);
        assertEquals(2, steps.size());
        assertFalse(steps.getFirst().args().containsKey("name"));
        assertEquals("2027-01-01", steps.getLast().args().get("day"));
        assertNull(TaskFlow.start(tools, user("crm:plan:create"), steps).draft());
    }

    @Test
    void pendingCannotSubmitOrSwitchBoundCustomer() {
        var steps =
                List.of(
                        new TaskFlow.Step("customer_create", "客户", Map.of()),
                        new TaskFlow.Step("customer_change", "协作人", Map.of()));
        var flow = new TaskFlow(steps, 1, "123", true);
        var pending = flow.interrupted(tools.today(), "请重新核对").draft();
        assertThrows(IllegalArgumentException.class, () -> tools.commit(user("*"), pending));
        var change =
                new AiView.Draft("customer_change", Map.of("_bound", "999"), null, tools.today());
        var reply = flow.wrap(new AiView.Reply(List.of(), List.of(), change));
        assertTrue(reply.draft().flow().pending());
        assertFalse(reply.draft().args().containsKey("_bound"));
        assertNull(flow.cancel().draft());
    }

    @Test
    void mixedOwnersAndAmbiguousDates() {
        var steps = TaskPlanner.plans(List.of("明天上午整理台账", "让周宁核对报价", "后天下午回访"), today, false);
        assertEquals(3, steps.size());
        assertEquals("周宁", steps.get(1).args().get("assignee"));
        assertFalse(steps.getLast().args().containsKey("assignee"));
        assertEquals("2027-01-02", steps.getLast().args().get("day"));
        assertTrue(TaskPlanner.plans(List.of("明天或后天上午送样", "明天下午回访"), today, true).isEmpty());
        assertTrue(TaskPlanner.plans(List.of("明天上午送样", "后天下午不用回访"), today, true).isEmpty());
    }

    @Test
    void approvalRequiresIndependentDecision() {
        var steps = TaskPlanner.leaveAndReview("明天帮我请个事假，顺便把陈晨那个补卡给批了", today);
        assertEquals(2, steps.size());
        assertEquals("oa_review", steps.getLast().tool());
        assertEquals("陈晨", steps.getLast().args().get("applicant"));
        assertFalse(steps.getLast().args().containsKey("reviewRequest"));
        assertFalse(steps.getLast().args().containsKey("decision"));
    }

    @Test
    void previousDayDeletionRequiresNewQuery() {
        var draft =
                new AiView.Draft(
                        "plan_delete",
                        Map.of("period", "daily"),
                        null,
                        LocalDate.parse(tools.today()).minusDays(1).toString());
        var reply = tools.resume(user("*"), draft);
        assertTrue(reply.blocks().toString().contains("日期已变化"));
        assertNull(reply.draft());
    }
}
