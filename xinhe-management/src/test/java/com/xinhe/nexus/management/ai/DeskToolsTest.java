package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.*;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.ObjectMapper;

import java.nio.file.*;
import java.time.*;
import java.util.*;

class DeskToolsTest {
    private final ObjectMapper json = new ObjectMapper();
    private final CrmService crm = mock(CrmService.class);
    private final ManagementUser user =
            new ManagementUser(
                    5, 2L, "广州分部", "admin", "演示", List.of("COMPANY_ADMIN"), List.of(), false, 1);
    private final ApprovalCenterService approvals = mock(ApprovalCenterService.class);
    private final DeskTools desk =
            new DeskTools(
                    crm,
                    approvals,
                    Clock.fixed(Instant.parse("2026-12-14T01:00:00Z"), ZoneId.of("Asia/Shanghai")));
    private final Map<String, Object> fixtures = new LinkedHashMap<>();

    private Reply capture(String k, Reply r) {
        var m = message(k, "cases", "assistant", r);
        var ids = new HashSet<String>();
        for (var a : r.actions()) assertTrue(ids.add(a.get("id").toString()));
        fixtures.put(k, m);
        return r;
    }

    private Reply act(Reply r, String action, Map<String, Map<String, Object>> inputs) {
        var offered =
                r.actions().stream()
                        .filter(a -> action.equals(a.get("id")))
                        .findFirst()
                        .orElseThrow();
        var forms =
                AiInputs.read(
                        json,
                        json.valueToTree(r.blocks()),
                        json.valueToTree(offered.get("formIds")),
                        inputs);
        return desk.act(user, r.draft(), action, forms);
    }

    @Test
    void isolation() {
        var c = new Cards("联合填写", Cards.Icon.plan, "");
        for (String k : List.of("one", "two"))
            c.form(k, List.of(Cards.Field.input("name", "名称", "text")), Map.of());
        var data = json.valueToTree(c.build(null).blocks());
        var keys = json.valueToTree(List.of("one", "two"));
        var result =
                AiInputs.read(
                        json,
                        data,
                        keys,
                        Map.of("one", Map.of("name", "甲"), "two", Map.of("name", "乙")));
        assertEquals("甲", result.form("one").get("name"));
        assertEquals("乙", result.form("two").get("name"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        AiInputs.read(
                                json,
                                data,
                                keys,
                                Map.of("one", Map.of("id", 5), "two", Map.of("name", "乙"))));
    }

    @Test
    void routes() {
        String[] questions = {
            "销售一组今天都安排了什么？我想看看每个人的计划。",
            "销售一组今天的计划完成得怎么样？",
            "我分出去的事，还有哪些没做完？",
            "明天帮我记三件事，上午回访青禾门窗，中午去看样品，下午整理报价。",
            "帮我找一下林晓负责的重点客户，只看我收藏过的。",
            "把青禾门窗加到我的收藏里吧。",
            "取消收藏青禾门窗",
            "青禾门窗以后交给陈晨负责，再让周宁一起跟进。",
            "今天该联系哪些客户？之前漏掉的也一起列出来。",
            "刚在线上和青禾门窗聊了，客户说预算紧。记一下，明天下午三点再联系，帮我建个计划。",
            "今天还有哪些事得处理？帮我一起理一下。"
        };
        for (int i = 0; i < questions.length; i++)
            assertEquals(
                    DeskTools.SPECS.get(i).name(),
                    TurnIntent.tool(questions[i], null),
                    questions[i]);
        assertEquals("plan_create", TurnIntent.tool("帮我建一条每日计划", null));
    }

    @Test
    void states() throws Exception {
        var names = List.of("陈晨", "林晓", "周宁");
        var rows = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < 12; i++)
            rows.add(
                    Map.of(
                            "id",
                            i + 1,
                            "name",
                            List.of("回访青禾门窗", "核对设计图", "整理报价单", "确认样品").get(i % 4),
                            "ownerId",
                            5,
                            "ownerName",
                            names.get(i / 4),
                            "assigneeUserId",
                            i / 4 + 5,
                            "assignerName",
                            "陈晨",
                            "completed",
                            i % 4 < 4 - i / 4));
        when(crm.planItems(
                        any(), eq(user), anyInt(), anyInt(), anyInt(), anyInt(), any(), any(),
                        any()))
                .thenReturn(Map.of("items", rows, "total", 12));
        capture("01", desk.open(user, "team_plans", Map.of()));
        assertTrue(
                capture("01b", desk.open(user, "team_plans", Map.of("member", "无匹配")))
                        .blocks()
                        .toString()
                        .contains("rows=[]"));
        var progress = capture("02", desk.open(user, "team_progress", Map.of()));
        assertTrue(progress.blocks().toString().contains("current=9"));
        capture("02b", act(progress, "incomplete", Map.of()));
        var assigned =
                capture("03", desk.open(user, "plan_assigned", Map.of("completed", "false")));
        capture(
                "03b",
                act(
                        assigned,
                        "filter",
                        Map.of(
                                "filters",
                                Map.of("direction", "in", "period", "daily", "completed", "all"))));
        var batch =
                capture(
                        "04",
                        desk.open(
                                user,
                                "plan_batch",
                                Map.of("day", "2026-12-15", "items", "上午回访青禾门窗；中午去看样品；下午整理报价")));
        var edit = capture("04b", act(batch, "edit:1", Map.of()));
        var changed =
                act(edit, "save:1", Map.of("item", Map.of("name", "中午查看新样品", "day", "2026-12-15")));
        assertEquals("中午查看新样品", changed.draft().args().get("name1"));
        var check = capture("04c", act(changed, "preview", Map.of()));
        verify(crm, never()).addPlanItem(any(), any(), any());
        when(crm.addPlanItem(any(), any(), any())).thenReturn(Map.of("id", 5));
        capture("04d", act(check, "confirm", Map.of()));
        verify(crm, times(3)).addPlanItem(any(), any(), any());
        assertEquals(
                "2", capture("04e", act(batch, "remove:1", Map.of())).draft().args().get("count"));
        var client = Map.of("customer", "青禾门窗");
        Map<String, Object> r =
                new HashMap<>(
                        Map.of(
                                "id",
                                1,
                                "version",
                                1,
                                "customerName",
                                "青禾门窗",
                                "ownerName",
                                "林晓",
                                "ownerUserId",
                                5,
                                "categoryId",
                                2,
                                "categoryPath",
                                "重点客户",
                                "customerNo",
                                "KH0001",
                                "phone",
                                "13800006688",
                                "collaboratorUserIds",
                                List.of()));
        when(crm.customers(eq(user), any(), any(), any(), any(), any())).thenReturn(List.of(r));
        when(crm.customer(user, 1)).thenReturn(r);
        when(crm.eligibleUsers(user))
                .thenReturn(
                        List.of(
                                Map.of("id", 5, "name", "林晓"),
                                Map.of("id", 6, "name", "陈晨"),
                                Map.of("id", 7, "name", "陈晨"),
                                Map.of("id", 8, "name", "周宁")));
        when(crm.memberDepartments(user, false))
                .thenReturn(
                        List.of(
                                Map.of("id", 6, "department", "采购组"),
                                Map.of("id", 7, "department", "仓储组")));
        when(crm.categories(user)).thenReturn(List.of(Map.of("id", 2, "categoryName", "重点客户")));
        r.put("isFavorite", true);
        var filter =
                capture(
                        "05",
                        desk.open(
                                user,
                                "customer_filter",
                                Map.of("owner", "林晓", "category", "重点客户", "favorite", "true")));
        capture("05b", act(filter, "adjust", Map.of()));
        when(crm.customers(user, "青禾门窗", null, null, null, true)).thenReturn(List.of());
        var favorite = capture("06", desk.open(user, "customer_favorite", client));
        capture("06b", act(favorite, "confirm", Map.of()));
        verify(crm).setFavorite(user, 1, true);
        when(crm.customers(user, "青禾门窗", null, null, null, true)).thenReturn(List.of(r));
        capture("06c", desk.open(user, "customer_unfavorite", client));
        var transfer =
                capture(
                        "07",
                        desk.open(
                                user,
                                "customer_transfer",
                                Map.of("customer", "青禾门窗", "owner", "陈晨", "partners", "周宁")));
        var confirm =
                capture(
                        "07b",
                        act(
                                transfer,
                                "preview",
                                Map.of(
                                        "transfer",
                                        Map.of("owner", "7", "partners", List.of("8")))));
        capture("07c", act(confirm, "confirm", Map.of()));
        verify(crm).transferCustomer(user,1L,7L,List.of(8L),1);
        when(crm.dueCustomers(user, LocalDate.parse("2026-12-14")))
                .thenReturn(
                        List.of(
                                Map.of(
                                        "id",
                                        1,
                                        "customerName",
                                        "青禾门窗",
                                        "ownerUserId",
                                        5,
                                        "nextAction",
                                        "确认报价",
                                        "dueAt",
                                        "2026-12-12 10:00")));
        var due = capture("08", desk.open(user, "follow_due", Map.of()));
        capture("08b", act(due, "filter", Map.of("filters", Map.of("due", "overdue"))));
        capture("08c", act(due, "note:1", Map.of()));
        var follow =
                capture(
                        "09",
                        desk.open(
                                user,
                                "follow_plan",
                                Map.of(
                                        "customer",
                                        "青禾门窗",
                                        "method",
                                        "线上",
                                        "content",
                                        "客户说预算紧",
                                        "nextActionAt",
                                        "2026-12-15T15:00")));
        var f =
                new HashMap<String, Object>(
                        Map.of(
                                "content",
                                "客户说预算紧",
                                "method",
                                "ONLINE",
                                "occurred",
                                "2026-12-14",
                                "createPlan",
                                true));
        Map<String, Object> plan = Map.of("name", "回访青禾门窗", "when", "2026-12-15T15:00");
        var joint = capture("09b", act(follow, "preview", Map.of("follow", f, "plan", plan)));
        capture("09c", act(joint, "confirm", Map.of()));
        f.put("createPlan", false);
        assertThrows(
                IllegalArgumentException.class,
                () -> act(follow, "preview", Map.of("follow", f, "plan", plan)));
        var only = act(follow, "preview", Map.of("follow", f));
        capture("09d", act(only, "confirm", Map.of()));
        verify(crm, times(4)).addPlanItem(any(), any(), any());
        verify(crm, times(2)).addFollowup(any(), eq(1L), any());
        when(approvals.tasks(eq(user), eq(2L), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(Map.of("items", List.of()));
        when(approvals.tasks(user, 2L, ApprovalCenterService.Kind.LEAVE, null, null, null, 1, 100))
                .thenReturn(
                        Map.of(
                                "items",
                                List.of(
                                        Map.of(
                                                "id",
                                                3,
                                                "accountId",
                                                5,
                                                "companyId",
                                                2,
                                                "applicantName",
                                                "陈晨",
                                                "type",
                                                "LEAVE",
                                                "documentNo",
                                                "QJ0003"))));
        var summary = capture("10", desk.open(user, "work_summary", Map.of()));
        capture("10b", act(summary, "scope:approval", Map.of()));
        assertEquals(28, fixtures.size());
        if (System.getProperty("ai.fixtures") != null)
            Files.writeString(
                    Path.of(System.getProperty("ai.fixtures")), json.writeValueAsString(fixtures));
    }
}
