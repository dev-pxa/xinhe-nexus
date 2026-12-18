package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;
import static com.xinhe.nexus.management.ai.BatchCards.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.xinhe.nexus.management.service.CrmService;

import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;
import java.util.stream.IntStream;

class WorkflowSafetyTest {
    @Test
    void explicitlyNamedPlansAreSeparateTargets() {
        var args =
                new LinkedHashMap<>(
                        Map.of("keyword", "回访青禾门窗和核对报价单", "customer", "青禾门窗", "completed", "true"));
        WorkflowLanguage.normalize(
                "plan_adjust", "明天回访青禾门窗和核对报价单这两件事，都调成高优先级。", args, LocalDate.of(2026, 12, 15));
        assertEquals("priority", args.get("mode"));
        assertEquals("2026-12-16", args.get("sourceDay"));
        assertEquals(List.of("回访青禾门窗", "核对报价单"), split(args.get("keyword")));
        assertFalse(args.containsKey("customer"));
        assertFalse(args.containsKey("completed"));
    }

    @Test
    void correctionKeepsAppointmentSeparateFromActionAndOriginalDay() {
        var today = LocalDate.of(2026, 12, 15);
        var args =
                new LinkedHashMap<>(
                        Map.of(
                                "field",
                                "next",
                                "replacement",
                                "2026-12-18T10:00",
                                "sourceDay",
                                "2026-12-18"));
        WorkflowLanguage.normalize("follow_correct", "原木工坊上回跟进的时间写错了，下次回访改到周五下午三点。", args, today);
        assertEquals(Map.of("field", "when", "replacement", "2026-12-18T15:00"), args);
        args.put("field", "next");
        WorkflowLanguage.normalize("follow_correct", "昨天那条跟进写错了，下一步行动改成提供报价。", args, today);
        assertEquals("next", args.get("field"));
        assertEquals("2026-12-14", args.get("sourceDay"));
        assertNull(WorkflowLanguage.appointment("周五下午三点十五分", today));
    }

    @Test
    void repeatActionStaysAmbiguousAndUsesOriginalDate() {
        var day = LocalDate.of(2026, 12, 15);
        String q = "明天也帮我安排一下去南仓取样。";
        assertFalse(TurnIntent.compound(q));
        assertTrue(TurnIntent.compound("帮我创建一个客户，另外也帮我安排回访"));
        assertEquals("plan_adjust", TurnIntent.tool(q, null));
        var args = new LinkedHashMap<String, String>();
        args.put("customer", "南仓");
        args.put("keyword", "明天去南仓取样");
        args.put("completed", "true");
        WorkflowLanguage.normalize("plan_adjust", q, args, day);
        assertFalse(args.containsKey("customer"));
        assertFalse(args.containsKey("completed"));
        assertEquals("choose", args.get("mode"));
        assertEquals("去南仓取样", args.get("keyword"));
        assertEquals("2026-12-15", args.get("sourceDay"));
        assertEquals("2026-12-16", args.get("day"));
    }

    @Test
    void dateOfOriginalFollowUpIsNotTheFutureAppointment() {
        var args = new LinkedHashMap<String, String>();
        args.put("sourceDay", "2026-12-17");
        WorkflowLanguage.normalize(
                "follow_correct", "青禾昨天那条我写错了，预算是八千，不是一万八。", args, LocalDate.of(2026, 12, 15));
        assertEquals("2026-12-14", args.get("sourceDay"));
    }

    @Test
    void savedContactKeepsOnlyUnambiguousReferences() {
        assertTrue(Workflows.sameCustomer("青禾说周四下午三点再聊，帮我记到计划里", "青禾门窗"));
        assertTrue(Workflows.sameCustomer("周四下午三点回访他", "青禾门窗"));
        assertFalse(Workflows.sameCustomer("周四下午三点回访南森", "青禾门窗"));
        assertFalse(Workflows.sameCustomer("南森说周四再聊", "青禾门窗"));
    }

    @Test
    void namedAndOrdinalDateExceptionsStayInsideSelection() {
        var today = LocalDate.of(2026, 12, 15);
        var selected = List.of("a", "b", "c");
        var names = Map.of("_namea", "整理合同", "_nameb", "核对报价单", "_namec", "送样");
        var expected =
                Map.of("a", today.plusDays(1), "b", today.plusDays(2), "c", today.plusDays(1));
        assertEquals(expected, Workflows.adjustments(selected, names, "报价单放周四，另外两件明天做", today));
        assertEquals(expected, Workflows.adjustments(selected, names, "第二个放周四，其他的还是明天", today));
        assertTrue(Workflows.adjustments(selected, names, "第五个放周四", today).isEmpty());
        assertTrue(
                Workflows.adjustments(
                                selected,
                                Map.of("_namea", "报价单", "_nameb", "核对报价单"),
                                "报价单放周四",
                                today)
                        .isEmpty());
    }

    final Workflows flow = new Workflows(mock(CrmService.class), Clock.systemUTC());
    final Map<String, String> args = new LinkedHashMap<>(Map.of("range", "all"));
    final List<Candidate> rows =
            IntStream.rangeClosed(1, 23)
                    .mapToObj(i -> new Candidate("" + i, "计划" + i, "计划" + i, 1, null))
                    .toList();

    void start() {
        assertNotNull(
                flow.select(
                        "plan_adjust", args, rows, "open", EMPTY, "选择计划", Cards.Icon.plan, false));
    }

    void selectAll() {
        start();
        assertFalse(args.containsKey("_remaining"));
        var ids =
                new tools.jackson.databind.ObjectMapper()
                        .writeValueAsString(rows.stream().map(Candidate::id).toList());
        var selection = new AiInputs.Forms(Map.of("selection", Map.of("ids", ids)));
        assertNull(
                flow.select(
                        "plan_adjust",
                        args,
                        rows,
                        "pick",
                        selection,
                        "选择计划",
                        Cards.Icon.plan,
                        false));
    }

    @Test
    void batchesNeverExpand() {
        selectAll();
        assertEquals("21,22,23", args.get("_remaining"));
        var later = new AiInputs.Forms(Map.of("selection", Map.of("ids", "[\"21\"]")));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        flow.select(
                                "plan_adjust",
                                args,
                                rows,
                                "pick",
                                later,
                                "选择计划",
                                Cards.Icon.plan,
                                false));
        args.put("_selected", "1,3");
        var next = new ArrayList<>(rows);
        next.add(new Candidate("24", "新增计划", "新增计划", 1, null));
        nextBatch(args, next);
        assertEquals(List.of("21", "22", "23"), selected(args));
        assertFalse(args.containsKey("_remaining"));
    }

    @Test
    void staleRecordOrPermissionRevocationStopsSubmission() {
        selectAll();
        var changed = new ArrayList<>(rows);
        changed.set(21, new Candidate("22", "计划22", "计划22", 2, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> nextBatch(new LinkedHashMap<>(args), changed));
        changed.set(21, new Candidate("22", "计划22", "计划22", 1, "只读"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        flow.select(
                                "plan_adjust",
                                args,
                                changed,
                                "confirm",
                                EMPTY,
                                "选择计划",
                                Cards.Icon.plan,
                                false));
        assertThrows(IllegalArgumentException.class, () -> take(changed, List.of("22")));
        assertThrows(IllegalArgumentException.class, () -> take(rows, List.of("1", "1")));
        assertThrows(IllegalArgumentException.class, () -> take(rows, List.of("900")));
        assertThrows(
                IllegalArgumentException.class,
                () -> take(rows, rows.stream().map(Candidate::id).toList()));
    }

    @Test
    void ambiguousExclusionRequiresSelection() {
        args.put("exclude", "计划2");
        start();
        assertFalse(args.containsKey("_selected"));
        assertFalse(args.containsKey("_remaining"));
    }
}
