package com.xinhe.nexus.management.ai;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class TurnIntentTest {
    @Test
    void routesExplicitOperationsAndQuestions() {
        assertEquals("plan_create", TurnIntent.tool("帮我建一条今天的每日计划", null));
        assertEquals("customer_create", TurnIntent.tool("帮我新建一个客户，名字是双端验收", null));
        assertEquals("user_delete", TurnIntent.tool("删除本公司普通用户编号39，请先确认。", null));
        assertEquals("system_help", TurnIntent.tool("怎么创建每日计划？", null));
        assertEquals(
                "plan_create",
                TurnIntent.tool("名称是回访计划", new AiView.Draft("plan_create", Map.of(), null, "")));
    }

    @Test
    void preservesTheRequestedNameRegardlessOfModelChoice() {
        var args = new HashMap<>(Map.of("assignee", "41"));
        TurnIntent.assignee("计划名称双端验收同名指派1207，指派给验收同名员工。", args, null);
        assertEquals("验收同名员工", args.get("assignee"));
        var draft = new AiView.Draft("plan_create", Map.copyOf(args), null, "");
        TurnIntent.assignee("名称是本周回访", args, draft);
        assertEquals("验收同名员工", args.get("assignee"));
        TurnIntent.assignee("名称是回访，由我自己完成。", args, draft);
        assertFalse(args.containsKey("assignee"));
    }

    @Test
    void keepsTheAssigneeInConversationalDepartmentSelection() {
        var args = new HashMap<String, String>();
        TurnIntent.assignee("给陈晨安排个计划，让他下班前核数量。", args, null);
        assertEquals("陈晨", args.get("assignee"));
        var draft = new AiView.Draft("plan_create", Map.copyOf(args), null, "");
        TurnIntent.assignee("仓储组那个陈晨。", args, draft);
        assertEquals("陈晨 · 仓储组", args.get("assignee"));
        assertNull(TurnIntent.confirmation("这条别确认提交"));
        assertEquals("取消", TurnIntent.confirmation("算了，留着吧。"));
    }
}
