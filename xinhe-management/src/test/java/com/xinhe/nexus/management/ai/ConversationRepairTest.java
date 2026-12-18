package com.xinhe.nexus.management.ai;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.*;

class ConversationRepairTest {
    private final LocalDate today = LocalDate.of(2026, 12, 14);

    @Test
    void selectionMaintainsDayAndPermissions() {
        var choices =
                List.of(
                        new AiView.Candidate("1", "核对", "未完成", 0, null),
                        new AiView.Candidate("2", "回访", "已完成", 1, null),
                        new AiView.Candidate("3", "送货", "未完成", 2, "无权删除"));
        var s = new AiView.Selection(choices, List.of(), false);
        var draft =
                new AiView.Draft(
                        "plan_delete",
                        Map.of("targetDate", today.toString()),
                        null,
                        today.toString(),
                        s);
        assertEquals(List.of("1", "2"), TargetLookup.match(draft, "今天的全选。"));
        var other =
                new AiView.Draft(
                        "plan_delete",
                        Map.of("targetDate", today.plusDays(1).toString()),
                        null,
                        today.toString(),
                        s);
        assertNull(TargetLookup.match(other, "今天的全选。"));
        assertEquals("取消", TurnIntent.confirmation("等一下，先别删了。"));
        assertNull(TurnIntent.confirmation("别删送货，只删回访。"));
    }

    @Test
    void assigneeUsesExplicitNameAndDepartment() {
        var a = new HashMap<>(Map.of("assignee", "8"));
        TurnIntent.assignee("两件样品让林林下班前核一下，给他排到今天。", a, null);
        assertEquals("林林", a.get("assignee"));
        TurnIntent.assignee(
                "仓储组的那个，别弄错了。",
                a,
                new AiView.Draft("plan_create", Map.copyOf(a), null, today.toString()));
        assertEquals("林林 · 仓储组", a.get("assignee"));
    }

    @Test
    void readOnlyFavoriteQuestionsAreNotWrites() {
        assertEquals("customer_filter", TurnIntent.tool("我收藏里能看到了吗？", null));
        assertEquals("customer_filter", TurnIntent.tool("林林手上的工程客户里，哪几家是我点过星的？", null));
        assertEquals("customer_unfavorite", TurnIntent.tool("这家把星去掉吧。", null));
        assertEquals("取消", TurnIntent.confirmation("等下，先别转。"));
    }

    @Test
    void preserveWorkWhenRetiming() {
        assertEquals("下午三点，给客户回电", TurnArguments.retime("中午吃饭后给客户回电", "三点"));
        assertEquals("下午，前往仓库收货", TurnArguments.retime("一早，明早前往仓库收货", "下午"));
        var a = new HashMap<>(Map.of("name", "签收玻璃", "day", today.toString()));
        TurnArguments.apply("plan_create", "明儿一早签收玻璃，放明天，别算今天的。", a, null, today);
        assertEquals("2026-12-15", a.get("day"));
        assertTrue(a.get("content").contains("一早"));
    }

    @Test
    void customerCommentIsNotAScheduledFollowUp() {
        var args =
                new HashMap<>(
                        Map.of(
                                "method",
                                "电话",
                                "nextActionAt",
                                "2026-12-18T09:00",
                                "nextAction",
                                "再联系",
                                "commitment",
                                "确认方案"));
        var prior =
                new AiView.Draft(
                        "follow_add", Map.of("content", "等周五见设计师"), null, today.toString());
        TurnArguments.apply("follow_add", "客户说周五见完设计师再定，记一下。", args, prior, today);
        assertEquals(Map.of("method", "OTHER"), args);
        args.put("nextAction", "再回访");
        TurnArguments.apply("follow_add", "下次再回访。", args, prior, today);
        assertEquals("再回访", args.get("nextAction"));
    }
}
