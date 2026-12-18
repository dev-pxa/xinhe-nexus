package com.xinhe.nexus.management.ai;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.*;

class DialogueRegressionTest {
    private final LocalDate today = LocalDate.of(2026, 12, 17);

    @Test
    void deletionOnlyNarrowsOnCustomerClues() {
        assertTrue(TargetLookup.customerRelated(Map.of("name", "电话跟进青禾报价")));
        assertTrue(TargetLookup.customerRelated(Map.of("name", "整理资料", "remark", "需要回访")));
        assertTrue(TargetLookup.customerRelated(Map.of("name", "取样", "customerId", 1)));
        assertFalse(TargetLookup.customerRelated(Map.of("name", "清点合页")));
    }

    @Test
    void localEditsNeverReplaceOtherFields() {
        var initial = Map.of("name", "柏森装饰", "phone", "2025550163", "address", "科创路28号");
        var change = DraftPatch.parse(initial, "地址后面再加个三楼。");
        var next = change.apply(initial);
        assertEquals("科创路28号三楼", next.get("address"));
        var complete = CustomerDialogue.correction(next, "这个是老客户介绍来的，做工程的。");
        assertEquals("老客户推荐", complete.get("source"));
        assertEquals("工程客户", complete.get("category"));
        assertEquals(initial.get("name"), complete.get("name"));
        assertEquals(initial.get("phone"), complete.get("phone"));
        assertNull(DraftPatch.parse(initial, "再加个计划。"));
    }

    @Test
    void remarkOnlyAndAmbiguousRemoval() {
        var original = Map.of("name", "拿色板", "remark", "记得带合同");
        var appended = DraftPatch.parse(original, "再加一句，顺便问问尾款的事。").apply(original);
        assertEquals("记得带合同，顺便问问尾款的事", appended.get("remark"));
        var remove = DraftPatch.parse(appended, "合同不用带了，把那句去掉。");
        assertNull(remove.apply(Map.of("remark", "带合同，查合同")));
        var left = remove.apply(appended);
        assertEquals("顺便问问尾款的事", left.get("remark"));
        assertEquals(Map.of("name", "拿色板"), DraftPatch.parse(left, "算了，备注全清掉吧。").apply(left));
    }

    @Test
    void timeAndRoleSlots() {
        var a = new HashMap<>(Map.of("name", "重新算报价"));
        TurnArguments.apply("plan_create", "明天早上第一件事先把那份报价重新算一遍。", a, null, today);
        assertTrue(a.get("content").contains("第一件事"));
        assertEquals("早上第一件事，重新核算报价", TurnArguments.retime("上午：重新核算报价", "早上第一件事"));
        assertEquals("2026-12-18", a.get("day"));
        a.clear();
        TurnArguments.apply("customer_transfer", "云杉这家我下个月就不跟了，交给陈晨吧，周宁也得能一起跟。", a, null, today);
        assertEquals(Map.of("owner", "陈晨", "partners", "周宁"), a);
        a.clear();
        TurnArguments.apply("follow_plan", "刚跟云杉通完电话，嫌运费贵。", a, null, today);
        assertEquals("PHONE", a.get("method"));
    }

    @Test
    void queriesAndCommandsUseDistinctRoutes() {
        assertEquals("work_summary", TurnIntent.tool("我准备收工了，还有什么没处理的？要我批的也算上。", null));
        assertEquals("plan_create", TurnIntent.tool("这周得抽空把几个老客户都过一遍，好久没联系了，给我安排上。", null));
        assertEquals("plan_create", TurnIntent.tool("明天记得给青禾门窗打个电话，问问上周那份报价他们老板看了没。", null));
        assertEquals("plan_create", TurnIntent.tool("后天给青禾打个电话，看看报价合不合适。", null));
        assertNotEquals("plan_create", TurnIntent.tool("帮我看看明天给谁打电话。", null));
        assertEquals("plan_edit", TurnIntent.tool("明天去南仓那条，帮我改到下午。", null));
        assertEquals("oa_attendance", TurnIntent.tool("我昨天是不是忘打下班卡了？", null));
        assertEquals("oa_correction", TurnIntent.tool("昨天忘了打下班卡，帮我补到晚上六点半", null));
        assertEquals("", TurnContext.resumeDomain("对了，刚刚那个还没弄完的事，接着来吧。"));
    }
}
