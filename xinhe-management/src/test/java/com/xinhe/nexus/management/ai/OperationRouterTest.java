package com.xinhe.nexus.management.ai;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.*;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;

import tools.jackson.databind.ObjectMapper;

import java.util.*;

class OperationRouterTest {
    private final ObjectMapper json = new ObjectMapper();
    private final BusinessTools tools =
            new BusinessTools(mock(CrmService.class), mock(ManagementSystemService.class));

    private OperationRouter router(String... permissions) {
        var u =
                new ManagementUser(
                        9L, 3L, "广州分部", "test", "测试", List.of(), List.of(permissions), false, 1);
        return new OperationRouter(json, json.valueToTree(tools.definitions(u)), null);
    }

    private AiView.Draft draft(String name, Map<String, String> args) {
        return new AiView.Draft(name, args, null, "2026-12-14");
    }

    @Test
    void permissionProjectionAndFieldValidation() {
        var r = router("crm:plan:view");
        assertFalse(r.definition().inputSchema().contains("user_create"));
        assertFalse(r.definition().inputSchema().contains("submit_action"));
        for (var op : List.of("user_create", "submit_action", "plan_delete", "not_a_tool"))
            assertNull(
                    r.parse(
                                    json.writeValueAsString(
                                            Map.of("operation", op, "relation", "new")),
                                    "继续",
                                    null)
                            .tool());
        assertNull(
                r.parse(
                                "{\"operation\":\"plan_list\",\"relation\":\"new\",\"_continueSelection\":\"true\"}",
                                "查",
                                null)
                        .tool());
        assertNull(
                r.parse("{\"operation\":\"plan_list\",\"relation\":\"new\",\"day\":{}}", "查", null)
                        .tool());
    }

    @Test
    void invitationPermissionAndCorrectionsAreIndependentFromAccountCreation() {
        var old = router("system:user:create", "system:user:assign-position");
        assertFalse(old.names().contains("user_invite"));
        assertFalse(router("*").names().contains("user_create"));
        var allowed = router("hr:employee:onboarding:create", "system:user:update");
        assertTrue(allowed.names().contains("user_invite"));
        var first =
                allowed.parse(
                        """
{"operation":"user_invite","relation":"new","name":"李宁","position":"助理","phone":"13812349761","email":"ignore@example.com"}
""",
                        "李宁入职做助理",
                        null);
        assertEquals(Map.of("name", "李宁", "position", "助理"), first.args());
        var next =
                allowed.parse(
                        """
                        {"operation":"user_edit","relation":"continue","name":"李明"}
                        """,
                        "名字填错了，改成李明",
                        draft(first.tool(), first.args()));
        assertEquals("user_invite", next.tool());
        assertEquals(Map.of("name", "李明", "position", "助理"), next.args());
    }

    @Test
    void onlyContinueTheSameBusinessAndNeverTakeModelIds() {
        var r = router("*");
        var d =
                draft(
                        "customer_create",
                        Map.of("name", "春江", "address", "江畔路", "phone", "2025550109"));
        String input =
                "{\"operation\":\"customer_create\",\"relation\":\"continue\",\"name\":\"春江二店\",\"id\":\"9\"}";
        var next = r.parse(input, "名称改成春江二店", d);
        assertEquals("江畔路", next.args().get("address"));
        assertFalse(next.args().containsKey("id"));
        var other = r.parse(input, "另建一个客户叫春江二店", d);
        assertNull(other.prior());
        assertEquals(Map.of("name", "春江二店"), other.args());
        assertNull(
                r.parse("{\"operation\":\"plan_list\",\"relation\":\"continue\"}", "查一下工作", d)
                        .prior());
    }

    @Test
    void preserveScopeEvenAfterEmptyPageAndClearOnlyRequestedFilter() {
        var d =
                draft(
                        "plan_list",
                        Map.of(
                                "day",
                                "2026-12-16",
                                "completed",
                                "false",
                                "period",
                                "daily",
                                "page",
                                "2"));
        var choice =
                router("*")
                        .parse(
                                "{\"operation\":\"plan_list\",\"relation\":\"continue\",\"clear\":\"completed\"}",
                                "办完的也算上",
                                d);
        assertEquals(Map.of("day", "2026-12-16", "period", "daily"), choice.args());
        assertEquals("false", d.args().get("completed"));
    }

    @Test
    void ordinalReferencesUseTheLastPageAndMatchingEntityOnly() {
        List<Message> history =
                List.of(
                        AssistantMessage.builder()
                                .content("清单")
                                .properties(
                                        Map.of(
                                                "entity",
                                                "plan",
                                                "period",
                                                "weekly",
                                                "visibleIds",
                                                List.of("42", "27")))
                                .build(),
                        new UserMessage("第二条呢"));
        for (String text : List.of("第二条呢", "第3个", "第一条和第二条", "不要第二条")) {
            var args = new HashMap<String, String>();
            assertTrue(TargetLookup.bindOrdinal("plan_detail", args, text, history));
            if (text.equals("第二条呢")) assertEquals(Map.of("id", "27", "period", "weekly"), args);
            else assertEquals(Map.of("targetMode", "choose"), args);
        }
        var args = new HashMap<String, String>();
        TargetLookup.bindOrdinal("customer_edit", args, "第二家", history);
        assertFalse(args.containsKey("id"));
    }

    @Test
    void protectTranscriptAndBusinessState() {
        assertFalse(TurnContext.mask("电话 2025550123，密码是abcxyz").contains("abcxyz"));
        assertFalse(TurnContext.mask("2025550123").contains("555"));
        assertFalse(
                TurnContext.describe(
                                draft(
                                        "customer_transfer",
                                        Map.of(
                                                "ref",
                                                "541",
                                                "version",
                                                "9",
                                                "partnerIds",
                                                "[138]")))
                        .contains("541"));
        assertEquals(
                2,
                TurnContext.bounded(
                                List.of(
                                        new UserMessage("甲".repeat(6000)),
                                        new AssistantMessage("乙".repeat(6000)),
                                        new UserMessage("再看看")))
                        .size());
        assertNull(TurnContext.resumeDomain("继续删除这些计划"));
        assertFalse(TurnIntent.compound("今天还得加个事儿。"));
    }
}
