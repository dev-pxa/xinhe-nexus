package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;
import static com.xinhe.nexus.management.ai.Cards.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.*;
import com.xinhe.nexus.management.service.CrmService.*;

import java.time.*;
import java.util.*;

/**
 * MCP entry points only open cards. Writes consume a server-held, confirmed draft in the
 * conversation transaction.
 */
final class DeskTools extends CardSupport {
    static BusinessTools.Spec spec(
            String name, String title, String perm, boolean write, String... keys) {
        return new BusinessTools.Spec(
                name, title, perm.isEmpty() ? "" : "crm:" + perm, write, List.of(keys), List.of());
    }

    static final List<BusinessTools.Spec> SPECS =
            List.of(
                    spec(
                            "team_plans",
                            "查询团队或部门成员今天或本周的计划",
                            "plan:view",
                            false,
                            "team",
                            "member",
                            "day",
                            "period",
                            "completed"),
                    spec(
                            "team_progress",
                            "团队计划完成率和进度",
                            "plan:view",
                            false,
                            "team",
                            "day",
                            "period"),
                    spec(
                            "plan_assigned",
                            "我指派的或指派给我的计划",
                            "plan:view",
                            false,
                            "direction",
                            "completed",
                            "period",
                            "day"),
                    spec("plan_batch", "批量新建多条每日计划", "plan:create", true, "items", "day"),
                    spec(
                            "customer_filter",
                            "按负责人、分类及收藏状态筛选客户",
                            "customer:view",
                            false,
                            "owner",
                            "category",
                            "favorite",
                            "keyword"),
                    spec("customer_favorite", "收藏客户", "customer:view", true, "customer"),
                    spec("customer_unfavorite", "取消收藏客户", "customer:view", true, "customer"),
                    spec(
                            "customer_transfer",
                            "转交客户负责人并可设协作人",
                            "customer:owner:edit",
                            true,
                            "customer",
                            "owner",
                            "partners"),
                    spec("follow_due", "今日及逾期的待跟进客户", "followup:view", false, "due"),
                    spec(
                            "follow_plan",
                            "登记客户跟进并可同时建每日计划",
                            "followup:create",
                            true,
                            "customer",
                            "content",
                            "method",
                            "nextAction",
                            "nextActionAt"),
                    spec("work_summary", "今日工作汇总，待办、回访、待审核", "", false, "scope"),
                    spec(
                            "plan_adjust",
                            "复制、延期或按条件批量改期、改级别、完成已有计划",
                            "plan:view",
                            true,
                            "mode",
                            "sourceDay",
                            "day",
                            "period",
                            "keyword",
                            "customer",
                            "priority",
                            "completed",
                            "exclude",
                            "range"),
                    spec(
                            "customer_change",
                            "批量改客户分类、转交负责人、增减或替换协作人",
                            "customer:edit",
                            true,
                            "mode",
                            "customer",
                            "exclude",
                            "person",
                            "category",
                            "range"),
                    spec(
                            "customer_inactive",
                            "我负责的长期未联系或从未跟进客户",
                            "followup:view",
                            false,
                            "days",
                            "range"),
                    spec(
                            "follow_correct",
                            "为本人已保存的跟进追加更正",
                            "followup:create",
                            true,
                            "customer",
                            "sourceDay",
                            "field",
                            "replacement"),
                    spec(
                            "follow_schedule",
                            "为已有客户或跟进安排回访计划",
                            "plan:create",
                            true,
                            "customer",
                            "nextActionAt",
                            "exclude",
                            "range"),
                    spec(
                            "oa_review",
                            "查询待我审批的申请、查看详情、逐单审批或驳回",
                            "",
                            true,
                            "application",
                            "applicant",
                            "reviewRequest"),
                    spec(
                            "oa_attendance",
                            "查询本人的缺勤、缺卡、迟到和早退",
                            "",
                            false,
                            "fromDate",
                            "toDate",
                            "anomaly"),
                    spec(
                            "oa_leave",
                            "本人申请整日请假",
                            "",
                            true,
                            "leaveType",
                            "fromDate",
                            "toDate",
                            "reason"),
                    spec("oa_correction", "本人申请补打卡", "", true, "punchAt", "punchType", "reason"),
                    spec("work_report", "今日简报、明日安排、周总结及工作汇报文案", "", false, "scope"));

    static boolean supports(String tool) {
        return StaffCards.supports(tool) || SPECS.stream().anyMatch(s -> s.name().equals(tool));
    }

    static String label(String k) {
        return switch (k) {
            case "application" -> "审批类型 LEAVE 请假、CORRECTION 补卡、PROFILE 资料变更、EXPENSE 报销";
            case "applicant" -> "申请人姓名或报销单号，不含称谓";
            case "leaveType" -> "SICK 病假、PERSONAL 事假、COMPENSATORY 调休假、OTHER 其他";
            case "fromDate" -> "请假或考勤起始日期 yyyy-MM-dd";
            case "toDate" -> "请假或考勤结束日期 yyyy-MM-dd，含当天";
            case "reason" -> "用户说明的申请原因，不可编造";
            case "anomaly" -> "缺卡 missing、迟到 late、早退 early、缺勤 absent，默认全部";
            case "punchAt" -> "明确补卡日期和时间 yyyy-MM-ddTHH:mm，时间不明留空";
            case "punchType" -> "上班 IN，下班 OUT";
            case "team" -> "部门原名，泛指团队时省略";
            case "member" -> "成员姓名";
            case "direction" -> "发出 out 或收到 in";
            case "items" -> "计划名称，以中文分号分隔，每项保留上午下午等时间信息";
            case "favorite" -> "收藏 true，未收藏 false";
            case "due" -> "全部 all，今日 today，逾期 overdue";
            case "mode" ->
                    "计划 move改期、copy复制、choose不确定、priority改级别、finish完成、undo恢复；客户"
                            + " add增加协作人、remove移除、replace替换、transfer转交、category分类";
            case "range" -> "all明确全部，mine本人，never从未联系；未明确全选时不填";
            case "sourceDay" -> "要查的原计划或原跟进日期 yyyy-MM-dd，与新日期 day 区分";
            case "person" -> "用户明确提到的人员姓名，多人用顿号分隔";
            case "exclude" -> "排除的名称，用顿号分隔";
            case "field" -> "更正字段 content、feedback、amount、next、when、commitment";
            case "replacement" -> "更正后的单个字段值，金额用数字，时间 yyyy-MM-ddTHH:mm";
            case "days" -> "未联系天数，默认30";
            case "scope" ->
                    "work_summary: all、plans、follow、approval；work_report: 今日 today、明日 tomorrow、本周"
                            + " week、今日文字 report、本周文字 weeklyReport";
            default -> k;
        };
    }

    final OaCards oa;
    private final ApprovalCenterService approvals;
    private final PlanCards plan;
    final Workflows workflows;
    private final CustomerCards customer;

    DeskTools(CrmService crm, ApprovalCenterService approvals, Clock clock) {
        this(crm, approvals, clock, null, null);
    }

    DeskTools(
            CrmService crm,
            ApprovalCenterService approvals,
            Clock clock,
            AttendanceService attendance,
            AttendanceLeaveService leave) {
        super(crm, clock);
        oa = new OaCards(approvals, attendance, leave, clock);
        this.approvals = approvals;
        plan = new PlanCards(crm, clock);
        customer = new CustomerCards(crm, clock);
        workflows = new Workflows(crm, clock);
    }

    Reply open(ManagementUser u, String tool, Map<String, String> raw) {
        var a = new LinkedHashMap<String, String>();
        raw.forEach(
                (k, v) -> {
                    if (v != null && !v.isBlank()) {
                        if (v.length() > 2000) throw new IllegalArgumentException("内容过长");
                        a.put(k, v.strip());
                    }
                });
        if (OaCards.supports(tool)) return oa.open(u, tool, a);
        if (Workflows.supports(tool)) return workflows.open(u, tool, a);
        if (tool.equals("customer_transfer") && !can(u, "customer:edit"))
            throw new IllegalArgumentException("没有修改客户的权限");
        if (tool.equals("plan_batch")) {
            var tasks =
                    Arrays.stream(a.getOrDefault("items", "").split("[；;\\n]"))
                            .map(String::strip)
                            .filter(s -> !s.isEmpty())
                            .toList();
            if (tasks.size() > 20) throw new IllegalArgumentException("每批最多创建20条计划");
            for (int i = 0; i < tasks.size(); i++) {
                a.put("name" + i, tasks.get(i));
                a.put("day" + i, a.getOrDefault("day", today().toString()));
            }
            a.put("count", "" + tasks.size());
            a.remove("items");
        }
        if (Set.of("customer_favorite", "customer_unfavorite", "customer_transfer", "follow_plan")
                .contains(tool)) {
            var customers = crm.customers(u, a.get("customer"), null, null, null, null);
            if (customers.isEmpty()) return Reply.say("没有找到可办理的客户，请核对客户名称。");
            if (customers.size() > 1 || !a.containsKey("customer")) {
                var c = new Cards("请选择客户", Icon.customer, "共 " + customers.size() + " 家");
                var opts =
                        customers.stream()
                                .map(
                                        r ->
                                                opt(
                                                        key(r),
                                                        str(r, "customerName")
                                                                + " · "
                                                                + str(r, "customerNo")
                                                                + " · "
                                                                + str(r, "ownerName")))
                                .toList();
                c.form("target", List.of(Field.select("ref", "客户", opts, "dropdown")), Map.of());
                c.step("choose", "target");
                return c.build(draft(tool, a));
            }
            a.put("ref", key(customers.getFirst()));
        }
        return render(u, tool, a, "open", new AiInputs.Forms(Map.of()));
    }

    Reply act(ManagementUser u, Draft d, String cmd, AiInputs.Forms forms) {
        if (!today().toString().equals(d.day()))
            throw new IllegalArgumentException("日期已变化，请重新发起操作");
        var a = new LinkedHashMap<>(d.args());
        if (cmd.equals("confirm") && !truth(a, "ready"))
            throw new IllegalArgumentException("请先核对内容");
        if (OaCards.supports(d.tool())) return oa.act(u, d, cmd, forms);
        if (Workflows.supports(d.tool())) return workflows.act(u, d, cmd, forms);
        if (cmd.startsWith("page:")) a.put("page", "" + index(cmd));
        else a.remove("page");
        if (cmd.equals("choose")) a.put("ref", forms.form("target").get("ref"));
        if (cmd.startsWith("note:")) {
            if (!can(u, "followup:create")) throw new IllegalArgumentException("无权登记跟进");
            var next = new LinkedHashMap<String, String>();
            next.put("ref", cmd.substring(5));
            next.put("returnDue", a.getOrDefault("due", "all"));
            return render(u, "follow_plan", next, "open", forms);
        }
        if (cmd.equals("backDue")) return open(u, "follow_due", Map.of("due", a.get("returnDue")));
        return render(u, d.tool(), a, cmd, forms);
    }

    private Reply render(
            ManagementUser u,
            String tool,
            Map<String, String> a,
            String cmd,
            AiInputs.Forms forms) {
        return switch (tool) {
            case "team_plans", "team_progress", "plan_assigned" ->
                    plan.plans(u, tool, a, cmd, forms);
            case "plan_batch" -> plan.batch(u, a, cmd, forms);
            case "customer_filter" -> customer.customers(u, a, cmd, forms);
            case "follow_due" -> customer.due(u, a, cmd, forms);
            case "work_summary" -> summary(u, a, cmd);
            default -> {
                var r = crm.customer(u, Long.parseLong(a.get("ref")));
                String version = str(r, "version");
                if (a.putIfAbsent("version", version) != null && !version.equals(a.get("version")))
                    throw new IllegalArgumentException("客户已变化，请重新核对");
                yield switch (tool) {
                    case "customer_transfer" -> customer.transfer(u, a, r, cmd, forms);
                    case "follow_plan" -> customer.follow(u, a, r, cmd, forms);
                    case "customer_favorite", "customer_unfavorite" ->
                            customer.favorite(u, tool, a, r, cmd);
                    default -> throw new IllegalArgumentException("操作无效");
                };
            }
        };
    }

    @SuppressWarnings("unchecked")
    private Reply summary(ManagementUser u, Map<String, String> a, String cmd) {
        if (cmd.startsWith("scope:")) a.put("scope", cmd.substring(6));
        String scope = a.getOrDefault("scope", "all");
        boolean all = scope.equals("all");
        var groups = new LinkedHashMap<String, List<Map<String, Object>>>();
        if (can(u, "plan:view"))
            groups.put(
                    "plans",
                    plan.plansFor(u, today(), false, true).stream()
                            .filter(
                                    r ->
                                            !yes(r.get("completed"))
                                                    && PlanCards.executor(r).equals("" + u.id()))
                            .toList());
        if (can(u, "customer:view") && can(u, "followup:view"))
            groups.put(
                    "follow",
                    crm.dueCustomers(u, today()).stream()
                            .filter(r -> mine(u, r.get("ownerUserId")))
                            .toList());
        var tasks = new ArrayList<Map<String, Object>>();
        if (approvals != null)
            for (var kind :
                    List.of(
                            ApprovalCenterService.Kind.LEAVE,
                            ApprovalCenterService.Kind.CORRECTION,
                            ApprovalCenterService.Kind.PROFILE,
                            ApprovalCenterService.Kind.EXPENSE)) {
                for (int page = 1; ; page++) {
                    var result =
                            approvals.tasks(u, u.companyId(), kind, null, null, null, page, 100);
                    var data = (List<Map<String, Object>>) result.get("items");
                    tasks.addAll(data);
                    if (data.size() < 100) break;
                }
            }
        groups.put("approval", tasks);
        int total = groups.values().stream().mapToInt(List::size).sum();
        var c = new Cards("今天还有 " + total + " 件事", Icon.schedule, today().toString());
        var names = Map.of("plans", "未完成计划", "follow", "待跟进客户", "approval", "待我审核");
        var icons = Map.of("plans", Icon.plan, "follow", Icon.follow, "approval", Icon.approval);
        var types =
                Map.of("LEAVE", "请假申请", "CORRECTION", "补卡申请", "PROFILE", "资料变更", "EXPENSE", "费用报销");
        var metrics = new ArrayList<Metric>();
        groups.forEach(
                (k, rows) ->
                        metrics.add(
                                new Metric(
                                        names.get(k),
                                        rows.size(),
                                        c.change("scope:" + k, names.get(k)))));
        c.metrics(metrics);
        groups.forEach(
                (k, rows) -> {
                    if (!all && !scope.equals(k)) return;
                    c.heading(names.get(k), icons.get(k), "共 " + rows.size() + " 项");
                    var items = new ArrayList<Item>();
                    for (var r : all ? rows.stream().limit(1).toList() : slice(a, rows, 5)) {
                        items.add(
                                switch (k) {
                                    case "plans" ->
                                            new Item(
                                                    str(r, "name"),
                                                    "未完成",
                                                    c.detail("dailyPlan.item", key(r)));
                                    case "follow" ->
                                            new Item(
                                                    str(r, "customerName"),
                                                    str(r, "dueAt"),
                                                    c.detail("customer.detail", key(r)));
                                    default ->
                                            new Item(
                                                    str(r, "applicantName")
                                                            + " · "
                                                            + types.getOrDefault(
                                                                    str(r, "type"), "待审核申请"),
                                                    str(r, "documentNo"),
                                                    c.route(
                                                            "approval.detail",
                                                            Map.of(
                                                                    "id",
                                                                    key(r),
                                                                    "company",
                                                                    str(r, "companyId"),
                                                                    "account",
                                                                    str(r, "accountId"),
                                                                    "type",
                                                                    str(r, "type")),
                                                            "查看申请"));
                                });
                    }
                    c.list(items, "compact", "暂无事项");
                    if (!all) pages(c, a, rows.size(), 5);
                });
        if (!all) c.buttons(c.change("scope:all", "查看全部事项"));
        return c.build(draft("work_summary", a));
    }
}
