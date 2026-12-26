package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.*;
import com.xinhe.nexus.management.service.ApprovalCenterService.Kind;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.ObjectMapper;

import java.nio.file.*;
import java.time.*;
import java.util.*;

class OaCardsTest {
    final ManagementUser u =
            new ManagementUser(
                    8, 2L, "广州分部", "tester", "张明", List.of("COMPANY_ADMIN"), List.of(), false, 1);
    final ApprovalCenterService approvals = mock(ApprovalCenterService.class);
    final AttendanceLeaveService leave = mock(AttendanceLeaveService.class);
    final AttendanceService attendance = mock(AttendanceService.class);
    final Clock clock =
            Clock.fixed(Instant.parse("2026-12-15T01:00:00Z"), ZoneId.of("Asia/Shanghai"));
    final DeskTools tools =
            new DeskTools(mock(CrmService.class), approvals, clock, attendance, leave);
    final ObjectMapper json = new ObjectMapper();
    final Map<String, Object> fixtures = new LinkedHashMap<>();

    Reply capture(String id, Reply r) {
        fixtures.put(id, message(id, "cases", "assistant", r));
        return r;
    }

    Reply act(Reply r, String cmd, Map<String, Map<String, Object>> input) {
        var action =
                r.actions().stream()
                        .filter(it -> cmd.equals(it.get("id")))
                        .findFirst()
                        .orElseThrow();
        var forms =
                AiInputs.read(
                        json,
                        json.valueToTree(r.blocks()),
                        json.valueToTree(action.get("formIds")),
                        input);
        return tools.act(u, r.draft(), cmd, forms);
    }

    Map<String, Object> task(long id, String name, String kind, String node) {
        return new LinkedHashMap<>(
                Map.of(
                        "id",
                        id,
                        "companyId",
                        2L,
                        "accountId",
                        8L,
                        "applicantName",
                        name,
                        "type",
                        kind,
                        "node",
                        node,
                        "submittedAt",
                        "2026-12-14 16:25:00",
                        "documentNo",
                        kind.equals("EXPENSE") ? "BX-20261214-019" : ""));
    }

    Reply pending() {
        var t = task(52, "林晓", "LEAVE", "PENDING_MANAGER");
        var e = task(31, "陈晨", "EXPENSE", "REVIEWING");
        var p = task(37, "周宁", "PROFILE", "PENDING");
        var b = task(39, "李文", "CORRECTION", "PENDING");
        when(approvals.myOaTasks(u, null, null, 1, 5))
                .thenReturn(Map.of("total", 4, "items", List.of(t, e, p, b)));
        when(approvals.detail(u, 2, 8, Kind.LEAVE, 52))
                .thenReturn(
                        Map.of(
                                "task",
                                t,
                                "data",
                                Map.of(
                                        "leaveType",
                                        "PERSONAL",
                                        "startDate",
                                        "2026-12-16",
                                        "endDate",
                                        "2026-12-17",
                                        "leaveDays",
                                        2,
                                        "reason",
                                        "家里有事，周三和周四要回趟老家。已经和周宁交接了仓库盘点，客户那边也提前约好了周五再联系。")));
        when(approvals.detail(u, 2, 8, Kind.EXPENSE, 31))
                .thenReturn(
                        Map.of(
                                "task",
                                e,
                                "data",
                                Map.of(
                                        "totalAmount",
                                        "680.00",
                                        "applicantOrgName",
                                        "销售一组",
                                        "version",
                                        3)));
        when(approvals.detail(u, 2, 8, Kind.PROFILE, 37))
                .thenReturn(
                        Map.of(
                                "task",
                                p,
                                "data",
                                Map.of(
                                        "beforeData",
                                        "{}",
                                        "afterData",
                                        "{\"gender\":\"MALE\",\"address\":\"不要展示详细地址\"}")));
        when(approvals.detail(u, 2, 8, Kind.CORRECTION, 39))
                .thenReturn(
                        Map.of(
                                "task",
                                b,
                                "data",
                                Map.of(
                                        "punchType",
                                        "OUT",
                                        "requestedPunchTime",
                                        "2026-12-14T18:10",
                                        "reason",
                                        "外出拜访客户，忘记打下班卡。")));
        return tools.open(u, "oa_review", Map.of());
    }

    AttendanceLeaveService.Preview preview() {
        var day =
                json.convertValue(
                        Map.of("date", "2026-12-16", "dayType", "WORKDAY"),
                        AttendanceLeaveService.Day.class);
        return new AttendanceLeaveService.Preview(List.of(day), List.of(), "李悦", "王敏");
    }

    @Test
    void sampleFlows() throws Exception {
        var list = capture("01", pending());
        var detail = capture("02", act(list, "inspect:0", Map.of()));
        var error =
                capture("03", act(detail, "review", Map.of("review", Map.of("decision", "no"))));
        assertFalse(error.actions().stream().anyMatch(a -> "confirm".equals(a.get("id"))));
        var review =
                capture(
                        "04",
                        act(
                                error,
                                "review",
                                Map.of(
                                        "review",
                                        Map.of("decision", "no", "opinion", "请补充交接人电话后再提交。"))));
        assertNotNull(review.actions().getFirst().get("confirm"));
        verify(approvals, never()).decide(any(), anyLong(), anyLong(), any(), anyLong(), any());
        capture("05", act(review, "confirm", Map.of()));
        verify(approvals)
                .decide(
                        u,
                        2,
                        8,
                        Kind.LEAVE,
                        52,
                        new ApprovalCenterService.Decision(
                                false, "请补充交接人电话后再提交。", null, "PENDING_MANAGER"));
        capture("06", tools.oa.follow(u, list.draft(), "先看看第二条"));
        var profile = capture("07", act(list, "inspect:2", Map.of()));
        assertFalse(profile.blocks().toString().contains("不要展示"));
        assertTrue(profile.blocks().toString().contains("性别"));
        var punch = capture("08", act(list, "inspect:3", Map.of()));
        capture("09", tools.oa.follow(u, punch.draft(), "同意，已经核实"));
        when(attendance.listMine(eq(u), any(), any()))
                .thenReturn(
                        List.of(
                                Map.of("punchDate", "2026-12-15", "status", "WAITING_OUT"),
                                Map.of(
                                        "punchDate",
                                        "2026-12-14",
                                        "status",
                                        "MISSING_OUT",
                                        "late",
                                        1),
                                Map.of("punchDate", "2026-12-11", "status", "LATE_EARLY"),
                                Map.of("punchDate", "2026-12-10", "status", "ABSENT")));
        var missing = capture("10", tools.open(u, "oa_attendance", Map.of()));
        assertTrue(missing.blocks().toString().contains("3 天"));
        var form = capture("11", act(missing, "fix:0", Map.of()));
        assertEquals("OUT", form.draft().args().get("punchType"));
        var fix =
                capture(
                        "12",
                        act(
                                form,
                                "settings",
                                Map.of(
                                        "settings",
                                        Map.of(
                                                "punchAt",
                                                "2026-12-14T18:20",
                                                "punchType",
                                                "OUT",
                                                "reason",
                                                "拜访客户回来忘记打卡"))));
        capture("13", act(fix, "confirm", Map.of()));
        verify(attendance)
                .createCorrection(
                        eq(u),
                        argThat(
                                x ->
                                        x.latitude() == null
                                                && x.longitude() == null
                                                && x.punchType().equals("OUT")));
        var request = capture("14", tools.open(u, "oa_leave", Map.of("leaveType", "PERSONAL")));
        when(leave.preview(eq(u), any(), any())).thenReturn(preview());
        var check =
                capture(
                        "15",
                        act(
                                request,
                                "settings",
                                Map.of(
                                        "settings",
                                        Map.of(
                                                "leaveType",
                                                "PERSONAL",
                                                "fromDate",
                                                "2026-12-16",
                                                "toDate",
                                                "2026-12-16",
                                                "reason",
                                                "家里有事，回去办理过户手续"))));
        capture("16", act(check, "confirm", Map.of()));
        verify(leave).create(eq(u), any(), isNull());
        when(attendance.listMine(eq(u), any(), any())).thenReturn(List.of());
        capture("17", tools.open(u, "oa_attendance", Map.of()));
        when(approvals.myOaTasks(u, null, null, 1, 5))
                .thenReturn(Map.of("items", List.of(), "total", 0));
        capture("18", tools.open(u, "oa_review", Map.of()));
        if (System.getProperty("ai.oa.fixtures") != null)
            Files.writeString(
                    Path.of(System.getProperty("ai.oa.fixtures")),
                    json.writeValueAsString(fixtures));
    }

    @Test
    void leavePreviewRetainsOnlyExplicitlySelectedCopies() {
        when(leave.preview(eq(u), any(), any())).thenReturn(preview());
        when(approvals.validateCopies(u,List.of(9L,10L))).thenReturn(List.of("同事甲","同事乙"));
        var values=Map.<String,Object>of("leaveType","SICK","reason","就医",
                "fromDate","2026-12-16","toDate","2026-12-16","ccUserIds","9,10");
        var form=tools.open(u,"oa_leave",Map.of("leaveType","SICK"));
        var preview=act(form,"settings",Map.of("settings",values));
        assertTrue(preview.blocks().toString().contains("同事甲、同事乙"));
        var edited=act(preview,"editCopies",Map.of());
        var cleared=new LinkedHashMap<>(values);
        cleared.remove("ccUserIds");
        var next=act(edited,"settings",Map.of("settings",cleared));
        act(next,"confirm",Map.of());
        verify(leave).create(eq(u),argThat(request->request.ccUserIds().isEmpty()),isNull());
    }

    @Test
    void approvalLockedToIdentityNodeAndDocumentVersion() {
        var pending = pending();
        var detail = act(pending, "inspect:1", Map.of());
        var preview = tools.oa.follow(u, detail.draft(), "同意");
        var other =
                new ManagementUser(9, 2L, "广州分部", "other", "李文", List.of(), List.of(), false, 1);
        assertThrows(
                IllegalArgumentException.class,
                () -> tools.act(other, preview.draft(), "confirm", BatchCards.EMPTY));
        when(approvals.detail(u, 2, 8, Kind.EXPENSE, 31))
                .thenReturn(
                        Map.of(
                                "task",
                                task(31, "陈晨", "EXPENSE", "REVIEWING"),
                                "data",
                                Map.of("version", 4)));
        assertThrows(IllegalArgumentException.class, () -> act(preview, "confirm", Map.of()));
        when(approvals.detail(u, 2, 8, Kind.LEAVE, 52))
                .thenReturn(
                        Map.of("task", task(52, "林晓", "LEAVE", "PENDING_FINAL"), "data", Map.of()));
        assertThrows(IllegalArgumentException.class, () -> act(pending, "inspect:0", Map.of()));
        verify(approvals, never()).decide(any(), anyLong(), anyLong(), any(), anyLong(), any());
    }

    @Test
    void staleAnomalyAndChangedCalendarCannotCommit() {
        when(attendance.listMine(eq(u), any(), any()))
                .thenReturn(List.of(Map.of("status", "MISSING_IN", "punchDate", "2026-12-14")));
        var list = tools.open(u, "oa_attendance", Map.of());
        when(attendance.listMine(eq(u), any(), any())).thenReturn(List.of());
        assertNull(act(list, "fix:0", Map.of()).draft());
        when(leave.preview(eq(u), any(), any())).thenReturn(preview());
        var card =
                tools.open(
                        u,
                        "oa_leave",
                        Map.of(
                                "fromDate",
                                "2026-12-16",
                                "toDate",
                                "2026-12-16",
                                "leaveType",
                                "SICK",
                                "reason",
                                "发烧"));
        when(leave.preview(eq(u), any(), any()))
                .thenReturn(new AttendanceLeaveService.Preview(List.of(), List.of(), null, null));
        assertNull(act(card, "confirm", Map.of()).draft());
        verify(leave, never()).create(any(), any(), any());
    }

    @Test
    void correctingDatesRetainsReasonAndRefreshesWorkingDays() {
        var day = LocalDate.now(clock).plusDays(1);
        when(leave.preview(eq(u), any(), any())).thenReturn(preview());
        var card =
                tools.open(
                        u,
                        "oa_leave",
                        Map.of(
                                "fromDate",
                                day.toString(),
                                "toDate",
                                day.toString(),
                                "leaveType",
                                "SICK",
                                "reason",
                                "去医院复诊"));
        var changed = tools.oa.follow(u, card.draft(), "改成后天，原因还是刚才那个");
        assertEquals("去医院复诊", changed.draft().args().get("reason"));
        assertEquals(day.plusDays(1).toString(), changed.draft().args().get("fromDate"));
        verify(leave).preview(u, day.plusDays(1), day.plusDays(1));
        verify(leave, never()).create(any(), any(), any());
        var args =
                new LinkedHashMap<>(
                        Map.of(
                                "fromDate",
                                day.toString(),
                                "toDate",
                                day.toString(),
                                "reason",
                                "有事",
                                "leaveType",
                                "PERSONAL"));
        OaLanguage.normalize("oa_leave", "我想请一天假", args, null, day);
        assertTrue(args.isEmpty());
    }

    @Test
    void missingPunchCanBePickedByPositionButNotMovedToAnotherDate() {
        when(attendance.listMine(eq(u), any(), any()))
                .thenReturn(List.of(Map.of("status", "MISSING_IN", "punchDate", "2026-12-14")));
        var list = tools.open(u, "oa_attendance", Map.of());
        var form = tools.oa.follow(u, list.draft(), "第一条帮我补一下");
        assertEquals("IN", form.draft().args().get("punchType"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        act(
                                form,
                                "settings",
                                Map.of(
                                        "settings",
                                        Map.of(
                                                "punchAt",
                                                "2026-12-13T09:10",
                                                "punchType",
                                                "IN",
                                                "reason",
                                                "忘了打卡"))));
        verify(attendance, never()).createCorrection(any(), any());
    }

    @Test
    void supportedRequestsAndBoundaries() {
        assertEquals("oa_review", TurnIntent.tool("我手头还有哪些单子等着我批？", null));
        assertEquals("oa_correction", TurnIntent.tool("昨天下班忘打卡了，帮我补一下", null));
        assertEquals("oa_leave", TurnIntent.tool("明天家里有事，请一天事假", null));
        assertNotNull(OaLanguage.unsupported("今晚得加班两小时，帮我提一下"));
        assertNotNull(OaLanguage.unsupported("这些全批了"));
        assertNotNull(OaLanguage.unsupported("帮我请半天事假"));
    }

    @Test
    void distinguishApplicantsFromSelfAndRespectCancellation() {
        for (var q :
                List.of(
                        "看看陈晨的补卡申请",
                        "帮我看看林晓的请假申请",
                        "我看下林晓的请假申请",
                        "周宁那张报销单拿出来我看看",
                        "林晓请假的那个我同意了",
                        "陈晨是不是又申请补卡了？")) {
            assertEquals("oa_review", TurnIntent.tool(q, null), q);
            var a = new HashMap<String, String>();
            OaLanguage.normalize("oa_review", q, a, null, LocalDate.now(clock));
            assertEquals(
                    q.contains("林晓") ? "林晓" : q.contains("周宁") ? "周宁" : "陈晨",
                    a.get("applicant"),
                    q);
        }
        assertEquals("oa_leave", TurnIntent.tool("明天家里有事，我想请假", null));
        assertEquals("取消", TurnIntent.confirmation("算了，先不批了"));
        assertEquals("oa_leave", TurnContext.resumeDomain("继续刚才那个假"));
    }

    @Test
    void previewOpinionAndReturnWithoutSubmitting() {
        var list = pending();
        var details = tools.oa.follow(u, list.draft(), "林晓那个我看一下");
        var ok = tools.oa.follow(u, details.draft(), "行，给她批了吧");
        assertEquals("yes", ok.draft().args().get("decision"));
        var expense = tools.oa.follow(u, list.draft(), "第二个");
        var noted = tools.oa.follow(u, expense.draft(), "没问题，同意，备注一下票据已经核对过了");
        assertEquals("票据已经核对过了", noted.draft().args().get("opinion"));
        var rejected = tools.oa.follow(u, details.draft(), "这人怎么又忘打卡了，给他退回去，让他把时间写清楚");
        assertEquals("no", rejected.draft().args().get("decision"));
        assertEquals("请把时间写清楚", rejected.draft().args().get("opinion"));
        assertNull(tools.oa.follow(u, details.draft(), "先别同意"));
        assertNull(tools.oa.follow(u, list.draft(), "同意").draft().args().get("_target"));
        verify(approvals, never()).decide(any(), anyLong(), anyLong(), any(), anyLong(), any());
    }

    @Test
    void preserveDatesAndCaptureOnlySpokenReasons() {
        var a =
                tools.open(
                        u,
                        "oa_attendance",
                        Map.of(
                                "fromDate",
                                "2026-12-14",
                                "toDate",
                                "2026-12-15",
                                "anomaly",
                                "early"));
        var next = tools.oa.follow(u, a.draft(), "迟到呢？");
        assertEquals("2026-12-14", next.draft().args().get("fromDate"));
        assertEquals("late", next.draft().args().get("anomaly"));
        assertEquals("家里有点事", OaLanguage.reason("明天家里有点事，帮我请一天事假", true));
        assertNull(OaLanguage.reason("后天请一天病假", true));
        assertEquals("下班走得急忘打卡了", OaLanguage.reason("昨天下班走得急忘打卡了，六点二十走的", false));
    }

    @Test
    void dateConflictKeepsEditableLeaveButNoConfirmUntilRevalidated() {
        var from = LocalDate.of(2026, 12, 16);
        var end = from.plusDays(2);
        when(leave.preview(u, from, end))
                .thenReturn(
                        new AttendanceLeaveService.Preview(
                                preview().days(), List.of(end), "李悦", "王敏"));
        when(leave.preview(u, from, from.plusDays(1))).thenReturn(preview());
        var conflict =
                tools.open(
                        u,
                        "oa_leave",
                        Map.of(
                                "fromDate",
                                from.toString(),
                                "toDate",
                                end.toString(),
                                "leaveType",
                                "PERSONAL",
                                "reason",
                                "回老家办事"));
        assertFalse(conflict.draft().args().containsKey("ready"));
        assertFalse(conflict.actions().stream().anyMatch(a -> "confirm".equals(a.get("id"))));
        var next = tools.oa.follow(u, conflict.draft(), "周五应该能赶回来，改成请两天吧");
        assertEquals("2026-12-17", next.draft().args().get("toDate"));
        assertEquals("回老家办事", next.draft().args().get("reason"));
        assertEquals("true", next.draft().args().get("ready"));
        verify(leave, never()).create(any(), any(), any());
    }

    @Test
    void bulkApprovalOffersOnlyIndividualReview() {
        var q = "这些申请都给我通过吧";
        assertEquals("oa_review", TurnIntent.tool(q, null));
        pending();
        var a = new HashMap<String, String>();
        OaLanguage.normalize("oa_review", q, a, null, LocalDate.now(clock));
        var list = tools.open(u, "oa_review", a);
        assertTrue(list.blocks().toString().contains("逐单"));
        assertFalse(list.draft().args().containsKey("_target"));
        var opened = tools.oa.follow(u, list.draft(), "那先处理第一个");
        assertFalse(opened.draft().args().containsKey("decision"));
        verify(approvals, never()).decide(any(), anyLong(), anyLong(), any(), anyLong(), any());
    }

    @Test
    void leaveTypeAndReasonContinueAnUnsubmittedRequest() {
        when(leave.preview(eq(u), any(), any())).thenReturn(preview());
        var card = tools.open(u, "oa_leave", Map.of("fromDate", "2026-12-16"));
        var oneDay = tools.oa.follow(u, card.draft(), "事假，就一天");
        var ready = tools.oa.follow(u, oneDay.draft(), "原因写家里老人需要陪诊");
        assertEquals("PERSONAL", ready.draft().args().get("leaveType"));
        assertEquals("家里老人需要陪诊", ready.draft().args().get("reason"));
        verify(leave).preview(u, LocalDate.of(2026,12,16), LocalDate.of(2026,12,16));
        verify(leave, never()).create(any(), any(), any());
    }
}
