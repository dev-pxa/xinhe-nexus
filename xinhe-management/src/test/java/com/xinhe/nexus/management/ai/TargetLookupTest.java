package com.xinhe.nexus.management.ai;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.CrmService;
import com.xinhe.nexus.management.service.ManagementSystemService;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.*;
import java.util.stream.IntStream;

class TargetLookupTest {
    private final LocalDate date = LocalDate.of(2026, 12, 8);
    private final ManagementUser user =
            new ManagementUser(
                    9L, 3L, "广州分部", "account", "测试", List.of("COMPANY_ADMIN"), List.of(), false, 1);
    private final CrmService crm = mock(CrmService.class);
    private final ManagementSystemService sys = mock(ManagementSystemService.class);
    private final BusinessTools tools = new BusinessTools(crm, sys);

    @Test
    void distinguishesSearchFromNewValuesAndDiscardsInventedId() {
        var parameters =
                new HashMap<>(Map.of("id", "555", "day", "2026-12-09", "targetName", "样品"));
        TargetLookup.bind("plan_edit", parameters, "把今天的样品计划改到明天", null, List.of(), date);
        assertFalse(parameters.containsKey("id"));
        assertEquals(date.toString(), parameters.get("targetDate"));
        assertEquals(date.plusDays(1).toString(), parameters.get("day"));
        assertEquals("样品", parameters.get("targetName"));
        TargetLookup.bind("customer_edit", parameters, "把编号 45 的客户改名", null, List.of(), date);
        assertEquals("45", parameters.get("id"));
    }

    @Test
    void unsupportedQualifiersAndExceptionsRequireUserSelection() {
        var args = new HashMap<String, String>();
        TargetLookup.bind("user_delete", args, "把我负责的员工全部删除", null, List.of(), date);
        assertEquals("choose", args.get("targetMode"));
        TargetLookup.bind("plan_delete", args, "除了回访今天的计划全部删除", null, List.of(), date);
        assertEquals("choose", args.get("targetMode"));
        TargetLookup.bind("plan_delete", args, "把我今天的每日计划全部删除", null, List.of(), date);
        assertEquals("all", args.get("targetMode"));
    }

    @Test
    void lookupIncludesLaterPagesAndExcludesNonDeletableRecords() {
        var plans =
                IntStream.rangeClosed(1, 101)
                        .mapToObj(
                                i ->
                                        Map.<String, Object>of(
                                                "id",
                                                i,
                                                "version",
                                                1,
                                                "name",
                                                "样品" + i,
                                                "sourceDate",
                                                date.toString(),
                                                "displayDate",
                                                date.toString(),
                                                "completed",
                                                false,
                                                "canDelete",
                                                i != 4))
                        .toList();
        when(crm.planItems(
                        CrmService.PlanPeriod.DAILY, user, 2026, 12, 1, 100, user.id(), date, null))
                .thenReturn(Map.of("items", plans.subList(0, 100), "total", 101));
        when(crm.planItems(
                        CrmService.PlanPeriod.DAILY, user, 2026, 12, 2, 100, user.id(), date, null))
                .thenReturn(Map.of("items", plans.subList(100, 101), "total", 101));
        var picker = tools.prepare(user, "plan_delete", Map.of("targetDate", date.toString()));
        assertEquals(101, picker.draft().selection().candidates().size());
        var selected = TargetLookup.match(picker.draft(), "全选");
        assertEquals(100, selected.size());
        assertFalse(selected.contains("4"));
        assertTrue(selected.contains("101"));
        assertEquals(List.of("1", "3"), TargetLookup.match(picker.draft(), "第一条和第三条"));
        assertThrows(
                IllegalArgumentException.class,
                () -> tools.select(user, picker.draft(), List.of("4"), Map.of()));
    }

    @Test
    void sameNameCustomersUseSingleChoiceForReadAndMultipleChoiceForWrites() {
        var customers =
                IntStream.rangeClosed(1, 2)
                        .mapToObj(
                                i ->
                                        Map.<String, Object>of(
                                                "id",
                                                i,
                                                "version",
                                                1,
                                                "customerName",
                                                "禾川",
                                                "customerNo",
                                                "KH" + i,
                                                "ownerName",
                                                "顾问" + i))
                        .toList();
        when(crm.customers(user, "禾川", null, null, null, null)).thenReturn(customers);
        var args = Map.of("targetName", "禾川");
        for (String tool :
                List.of("customer_detail", "follow_list", "customer_edit", "follow_add")) {
            var reply = tools.prepare(user, tool, args);
            assertEquals(2, reply.draft().selection().candidates().size());
            assertTrue(reply.blocks().toString().contains("KH2"));
            assertEquals(List.of("2"), TargetLookup.match(reply.draft(), "顾问2"));
            var write = tool.equals("customer_edit") || tool.equals("follow_add");
            assertTrue(reply.blocks().toString().contains("multiple=" + write));
        }
        var empty = tools.prepare(user, "customer_detail", Map.of("targetName", "库中没有的客户"));
        assertTrue(empty.blocks().toString().contains("没有找到符合条件"));
    }
}
