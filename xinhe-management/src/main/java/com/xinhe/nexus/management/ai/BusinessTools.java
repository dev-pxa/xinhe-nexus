package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.*;
import com.xinhe.nexus.management.service.CrmService.*;
import com.xinhe.nexus.management.service.ManagementDtos.*;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.*;
import java.util.*;

@Component
class BusinessTools {
    record Spec(
            String name,
            String title,
            String permission,
            boolean write,
            List<String> keys,
            List<String> required) {}

    private final CrmService crm;
    private final ManagementSystemService sys;
    private final EmployeeOnboardingService onboarding;
    private final TargetLookup lookup;
    private final Clock clock = Clock.system(ZoneId.of("Asia/Shanghai"));
    private final Map<String, Spec> specs = new LinkedHashMap<>();
    private static final Map<String, String> LABELS =
            Map.ofEntries(
                    Map.entry("period", "计划周期"),
                    Map.entry("day", "业务日期"),
                    Map.entry("topic", "使用帮助主题 daily、weekly、customer、follow 或 user"),
                    Map.entry("id", "目标记录编号"),
                    Map.entry("name", "名称"),
                    Map.entry("assignee", "指派员工"),
                    Map.entry("content", "内容"),
                    Map.entry("keyword", "关键词"),
                    Map.entry("phone", "联系电话"),
                    Map.entry("address", "详细地址"),
                    Map.entry("source", "来源渠道"),
                    Map.entry("category", "客户分类"),
                    Map.entry("position", "岗位"),
                    Map.entry("expiresInDays", "入职链接有效期（1 至 30 天，默认 7 天）"),
                    Map.entry("department", "部门"),
                    Map.entry("sourceTeam", "员工原部门"),
                    Map.entry("state", "账号操作，启用为 enable，停用为 disable"),
                    Map.entry("email", "邮箱"),
                    Map.entry("page", "页码"),
                    Map.entry("priority", "计划级别"),
                    Map.entry("customer", "关联客户"),
                    Map.entry("collaborator", "协助人"),
                    Map.entry("remark", "备注"),
                    Map.entry("owner", "负责人"),
                    Map.entry("partners", "协作人"),
                    Map.entry("occurredAt", "跟进时间"),
                    Map.entry("method", "跟进方式"),
                    Map.entry("feedback", "客户反馈"),
                    Map.entry("quoteSummary", "报价摘要"),
                    Map.entry("quoteAmount", "报价金额"),
                    Map.entry("commitment", "客户承诺"),
                    Map.entry("nextAction", "下一步行动"),
                    Map.entry("nextActionAt", "下一步行动时间"),
                    Map.entry("completed", "完成状态"));

    private final DeskTools desk;

    BusinessTools(CrmService crm, ManagementSystemService sys) {
        this(crm, sys, null);
    }

    BusinessTools(CrmService crm, ManagementSystemService sys, ApprovalCenterService approvals) {
        this(crm, sys, approvals, null, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    BusinessTools(
            CrmService crm,
            ManagementSystemService sys,
            ApprovalCenterService approvals,
            AttendanceService attendance,
            AttendanceLeaveService leave,
            EmployeeOnboardingService onboarding) {
        this.onboarding = onboarding;
        this.desk = new DeskTools(crm, approvals, clock, attendance, leave);
        for (var spec : DeskTools.SPECS) specs.put(spec.name(), spec);
        this.crm = crm;
        this.sys = sys;
        this.lookup = new TargetLookup(crm, sys);
        add("system_help", "查阅芯河操作手册中的操作步骤", "", false, "topic", "");
        add(
                "plan_list",
                "查询本人的每日或每周计划待办",
                "crm:plan:view",
                false,
                "period day completed page keyword",
                "");
        add("plan_detail", "查看计划详情", "crm:plan:view", false, "period id", "id");
        add(
                "plan_create",
                "创建计划项",
                "crm:plan:create",
                true,
                "period day name assignee content priority customer collaborator remark",
                "name");
        add(
                "plan_edit",
                "修改计划项",
                "crm:plan:edit",
                true,
                "period id day name assignee content priority customer collaborator remark",
                "id");
        add("plan_delete", "删除计划项", "crm:plan:delete", true, "period id", "id");
        add(
                "plan_completion",
                "设置计划完成状态",
                "crm:plan:view",
                true,
                "period id completed",
                "id completed");
        add("customer_list", "查询客户", "crm:customer:view", false, "keyword page", "");
        add("customer_detail", "客户详情", "crm:customer:view", false, "id", "id");
        add(
                "customer_create",
                "新建客户",
                "crm:customer:create",
                true,
                "name phone address source category owner partners remark",
                "name phone address source category");
        add(
                "customer_edit",
                "修改客户",
                "crm:customer:edit",
                true,
                "id name phone address source category",
                "id");
        add("follow_list", "查看客户跟进", "crm:followup:view", false, "id page", "id");
        add(
                "follow_add",
                "新增客户跟进",
                "crm:followup:create",
                true,
                "id content occurredAt method feedback quoteSummary quoteAmount commitment"
                        + " nextAction nextActionAt",
                "id content");
        add(
                "staff_directory",
                "查询部门成员、员工所在部门与岗位",
                "system:user:view",
                false,
                "member department page",
                "");
        add(
                "staff_position",
                "调整部门与岗位",
                "system:user:assign-position",
                true,
                "member sourceTeam department position",
                "");
        add("staff_manager", "设置部门负责人", "system:org:update", true, "member department", "");
        add("staff_status", "启用或停用员工账号", "system:user:update", true, "member sourceTeam state", "");
        add(
                "staff_access",
                "按岗位追加个人权限",
                "system:position:permission",
                true,
                "member sourceTeam department position",
                "");
        add("user_list", "查询当前公司用户", "system:user:view", false, "keyword page", "");
        add(
                "user_invite",
                "新建入职人员，生成入职链接",
                "hr:employee:onboarding:create",
                true,
                "name department position expiresInDays",
                "name position");
        add("user_edit", "修改当前公司用户资料", "system:user:update", true, "id name phone email", "id");
        add("user_delete", "删除当前公司用户", "system:user:delete", true, "id", "id");
    }

    private void add(
            String name, String title, String perm, boolean write, String keys, String required) {
        specs.put(
                name,
                new Spec(
                        name,
                        title,
                        perm,
                        write,
                        List.of(keys.split(" ")),
                        required.isEmpty() ? List.of() : List.of(required.split(" "))));
    }

    private boolean allowed(ManagementUser u, Spec s) {
        if (s.name().equals("system_help")) return !u.mustChangePassword();
        if (OaCards.supports(s.name()))
            return u.companyId() != null
                    && !u.mustChangePassword()
                    && !u.roles().contains("PLATFORM_ADMIN");
        if ((StaffCards.supports(s.name()) || s.name().startsWith("user_"))
                && u.roles().contains("PLATFORM_ADMIN")) return false;
        if (StaffCards.supports(s.name()) && !StaffCards.canUse(u, s.name())) return false;
        if (!Workflows.allowed(u, s.name())) return false;
        if (s.name().equals("user_invite") && (u.companyId() == null || u.companyId() <= 0))
            return false;
        if (s.name().equals("customer_transfer") && !CardSupport.can(u, "customer:edit"))
            return false;
        if (DeskTools.supports(s.name())
                && (s.name().startsWith("customer_") || s.name().startsWith("follow_"))
                && !CardSupport.can(u, "customer:view")) return false;
        return u.companyId() != null
                && !u.mustChangePassword()
                && (u.roles().contains("COMPANY_ADMIN")
                        || u.permissions().contains("*")
                        || s.name().equals("work_summary")
                        || s.name().equals("work_report")
                        || u.permissions().contains(s.permission()));
    }

    Spec spec(ManagementUser u, String name) {
        if ("user_create".equals(name))
            throw new ManagementException(HttpStatus.CONFLICT, "旧建号卡片已失效，请重新发起新建入职人员并生成入职链接。");
        Spec s = specs.get(name);
        if (s == null || !allowed(u, s))
            throw new ManagementException(HttpStatus.FORBIDDEN, "无权执行该业务操作");
        return s;
    }

    Map<String, Object> cardInfo(Draft draft) {
        var spec = specs.get(draft.tool());
        if ("user_create".equals(draft.tool()))
            return Map.of("title", "旧建号卡片已失效", "intent", "query");
        return Map.of("title", spec.title(), "intent", spec.write() ? "operation" : "query");
    }

    List<Map<String, Object>> definitions(ManagementUser u) {
        return specs.values().stream()
                .filter(s -> allowed(u, s))
                .map(
                        s -> {
                            var props = new LinkedHashMap<String, Object>();
                            for (String k : s.keys())
                                props.put(
                                        k,
                                        switch (k) {
                                            case "period" ->
                                                    Map.of(
                                                            "type",
                                                            "string",
                                                            "enum",
                                                            List.of("daily", "weekly"),
                                                            "description",
                                                            "每日 daily，每周 weekly");
                                            case "completed" ->
                                                    Map.of(
                                                            "type",
                                                            "string",
                                                            "enum",
                                                            List.of("true", "false"),
                                                            "description",
                                                            "完成 true，未完成 false");
                                            default ->
                                                    Map.of(
                                                            "type",
                                                            "string",
                                                            "description",
                                                            LABELS.getOrDefault(
                                                                    k, DeskTools.label(k)));
                                        });
                            if (s.required().contains("id")) {
                                props.put(
                                        "targetName",
                                        Map.of(
                                                "type",
                                                "string",
                                                "description",
                                                "用户所指的原名称、简称或员工姓名；不填新名称"));
                                if (s.name().startsWith("user_"))
                                    props.put(
                                            "targetDepartment",
                                            Map.of("type", "string", "description", "用户指定的原部门"));
                                if (s.name().startsWith("plan_")) {
                                    props.put(
                                            "targetDate",
                                            Map.of(
                                                    "type",
                                                    "string",
                                                    "description",
                                                    "查找原记录的日期 YYYY-MM-DD，不是要改到的新日期"));
                                    props.put(
                                            "targetStatus",
                                            Map.of(
                                                    "type",
                                                    "string",
                                                    "enum",
                                                    List.of("true", "false"),
                                                    "description",
                                                    "查找原记录的完成状态"));
                                }
                            }
                            return Map.<String, Object>of(
                                    "name",
                                    s.name(),
                                    "description",
                                    s.title()
                                            + (s.write() ? "。准备草稿，缺少字段可省略，由员工核对后提交。" : "。返回真实记录。"),
                                    "annotations",
                                    Map.of("readOnlyHint", !s.write()),
                                    "inputSchema",
                                    Map.of(
                                            "type",
                                            "object",
                                            "properties",
                                            props,
                                            "additionalProperties",
                                            false));
                        })
                .toList();
    }

    private static Long number(String v) {
        if (v == null || v.isBlank()) return null;
        try {
            return Long.valueOf(v);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("请提供列表中的数字记录编号");
        }
    }

    private static PlanPeriod period(Map<String, String> a) {
        return switch (a.getOrDefault("period", "daily")) {
            case "daily", "每日", "每天", "日", "每日计划" -> PlanPeriod.DAILY;
            case "weekly", "每周", "本周", "周", "每周计划" -> PlanPeriod.WEEKLY;
            default -> throw new IllegalArgumentException("请选择每日或每周计划");
        };
    }

    private static LocalDate start(PlanPeriod p, LocalDate date) {
        return p == PlanPeriod.WEEKLY ? date.with(DayOfWeek.MONDAY) : date;
    }

    private static boolean flag(String v) {
        if (!List.of("true", "false").contains(v)) throw new IllegalArgumentException("请明确完成状态");
        return Boolean.parseBoolean(v);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Object x) {
        return (List<Map<String, Object>>) x;
    }

    private Map<String, Object> target(ManagementUser u, String tool, Map<String, String> a) {
        Long id = number(a.get("id"));
        if (id == null) return Map.of();
        if (tool.startsWith("plan_")) return crm.planItem(period(a), u, id);
        if (tool.startsWith("user_"))
            return sys.listUsers(u, u.companyId(), null).stream()
                    .filter(r -> id.toString().equals(r.get("id").toString()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("未找到当前公司用户"));
        return crm.customer(u, id);
    }

    private List<Map<String, Object>> choices(ManagementUser u, String key) {
        return switch (key) {
            case "source" ->
                    List.of("抖音", "小红书", "老客户推荐", "设计师推荐", "材料商推荐", "扫楼", "其他").stream()
                            .map(s -> option(s, s))
                            .toList();
            case "assignee" ->
                    rows(crm.dailyPlanAssignmentOptions(u).get("employees")).stream()
                            .map(
                                    r ->
                                            option(
                                                    r.get("id"),
                                                    r.get("name") + " · " + r.get("department")))
                            .distinct()
                            .toList();
            case "priority" ->
                    List.of(
                            option("CRITICAL", "重要又紧急"),
                            option("IMPORTANT", "重要不紧急"),
                            option("URGENT", "紧急不重要"),
                            option("ROUTINE", "不重要不紧急"));
            case "method" ->
                    List.of(
                            option("VISIT", "拜访"),
                            option("PHONE", "电话"),
                            option("ONLINE", "线上"),
                            option("OTHER", "其他"));
            case "customer" ->
                    crm.myCustomers(u).stream()
                            .map(r -> option(r.get("id"), r.get("customerName")))
                            .toList();
            case "collaborator" ->
                    crm.planEligibleUsers(u).stream()
                            .map(r -> option(r.get("id"), r.get("name")))
                            .toList();
            case "owner", "partners" ->
                    crm.eligibleUsers(u).stream()
                            .map(r -> option(r.get("id"), r.get("name")))
                            .toList();
            case "category" ->
                    crm.categories(u).stream()
                            .map(r -> option(r.get("id"), r.get("categoryName")))
                            .toList();
            case "position" ->
                    sys.listPositions(u, u.companyId(), null).stream()
                            .filter(r -> "ENABLED".equals(r.get("status")))
                            .map(
                                    r ->
                                            option(
                                                    r.get("id"),
                                                    r.get("positionName")
                                                            + " · "
                                                            + r.get("orgName")))
                            .toList();
            default -> List.of();
        };
    }

    private static Map<String, Object> option(Object id, Object label) {
        return Map.of("value", id.toString(), "label", label.toString());
    }

    private record Guide(
            String steps, String source, String label, String route, String permission) {}

    private static final Map<String, Guide> GUIDES =
            Map.of(
                    "daily",
                            new Guide(
                                    "打开「每日计划」，点「新增计划项」，填写计划名称，按需选择协助人或指派员工，核对后保存。每日计划日期默认今天，可选择未来日期。",
                                    "CRM 客户销售 §5.4",
                                    "打开每日计划",
                                    "dailyPlan.list",
                                    "plan_list"),
                    "weekly",
                            new Guide(
                                    "打开「每周计划」，点「新增计划项」，填写计划名称和本周要办的事项，保存后可在本周列表查看。",
                                    "CRM 客户销售 §5.5",
                                    "打开每周计划",
                                    "weeklyPlan.list",
                                    "plan_list"),
                    "customer",
                            new Guide(
                                    "在「客户管理」点「新增客户」，填写名称、联系电话、详细地址，再选择来源和分类，核对后保存。",
                                    "CRM 客户销售 §5.2",
                                    "打开客户管理",
                                    "customer.list",
                                    "customer_list"),
                    "follow",
                            new Guide(
                                    "从客户列表或详情打开「跟踪记录」，选择跟进方式、填写沟通内容，可补充客户反馈和下次动作，然后保存跟踪记录。",
                                    "CRM 客户销售 §5.3",
                                    "打开客户管理",
                                    "customer.list",
                                    "customer_list"),
                    "user",
                            new Guide(
                                    "在「系统管理 →"
                                        + " 人员档案」选择「新建入职人员」，核对姓名、部门、岗位和有效期后生成入职链接。将链接发给新人，由本人填写资料并提交后创建账号。",
                                    "系统管理 · 人员档案",
                                    "打开人员档案",
                                    "employee.list",
                                    "user_invite"));

    private Reply help(ManagementUser user, String topic) {
        var guide = GUIDES.getOrDefault(Objects.toString(topic, ""), null);
        if (guide == null) return Reply.say("你想了解每日计划、每周计划、客户、跟进记录，还是员工账号的操作？");
        var blocks = new ArrayList<Map<String, Object>>();
        blocks.add(text(guide.steps()));
        blocks.add(text("操作手册 · " + guide.source()));
        if (!allowed(user, specs.get(guide.permission()))
                || ("user".equals(topic) && !user.roles().contains("COMPANY_ADMIN")))
            return new Reply(blocks, List.of(), null);
        List<Map<String, Object>> actions =
                List.of(
                        Map.of(
                                "id",
                                "open",
                                "kind",
                                "navigate",
                                "routeKey",
                                guide.route(),
                                "params",
                                Map.of(),
                                "label",
                                guide.label()));
        blocks.add(buttons(actions));
        return new Reply(blocks, actions, null);
    }

    private LocalDate businessDate(String day) {
        try {
            return LocalDate.parse(day);
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException("请使用年-月-日格式的有效日期");
        }
    }

    Reply prepare(ManagementUser u, String name, Map<String, String> raw) {
        if (DeskTools.supports(name)) {
            var spec = spec(u, name);
            if (!spec.keys().containsAll(raw.keySet()))
                throw new IllegalArgumentException("请检查操作参数");
            if (StaffCards.supports(name))
                return new StaffCards(sys, u, today(), name, raw, "open", BatchCards.EMPTY)
                        .render();
            return desk.open(u, name, raw);
        }
        if (spec(u, name).required().contains("id")
                && (raw.getOrDefault("id", "").isBlank() || "all".equals(raw.get("targetMode"))))
            return lookup(u, name, raw);
        return prepare(u, name, TargetLookup.businessArgs(raw), false);
    }

    Reply cardAction(ManagementUser user, Draft draft, String action, AiInputs.Forms forms) {
        if (action.equals("cancel")) {
            if (draft.tool().equals("follow_schedule") && draft.args().containsKey("_root")) {
                var response = Reply.say("已取消本次回访计划操作，已保存的跟进记录保持不变。");
                if (draft.args().containsKey("_customerName")
                        && CardSupport.can(user, "customer:view"))
                    response.blocks()
                            .getFirst()
                            .put(
                                    "recordRef",
                                    Map.of(
                                            "entity",
                                            "customer",
                                            "recordId",
                                            draft.args().get("_bound"),
                                            "name",
                                            draft.args().get("_customerName"),
                                            "period",
                                            ""));
                return response;
            }
            return Reply.say(CANCELLED);
        }
        spec(user, draft.tool());
        if (!today().equals(draft.day()))
            throw new ManagementException(HttpStatus.CONFLICT, "日期已变化，请重新核对");
        try {
            if (StaffCards.supports(draft.tool()))
                return new StaffCards(sys, user, today(), draft.tool(), draft.args(), action, forms)
                        .render();
            return desk.act(user, draft, action, forms);
        } catch (BatchCards.StaleBatch changed) {
            throw new ManagementException(HttpStatus.CONFLICT, changed.getMessage());
        }
    }

    String today() {
        return LocalDate.now(clock).toString();
    }

    Reply openStep(ManagementUser u, String name, Map<String, String> args) {
        spec(u, name);
        if (name.equals("customer_change")) {
            if (!args.containsKey("_bound")) throw new IllegalArgumentException("请先确认客户");
            return desk.workflows.open(u, name, args);
        }
        if (name.equals("plan_create")
                && args.containsKey("customer")
                && choices(u, "customer").stream()
                        .noneMatch(o -> args.get("customer").equals(o.get("value"))))
            return Reply.say("刚才保存的客户已不可关联，请先核对客户归属。");
        return prepare(u, name, args);
    }

    Reply moveCustomerPlans(ManagementUser u, LocalDate day) {
        spec(u, "plan_adjust");
        var args =
                new LinkedHashMap<>(
                        Map.of(
                                "mode",
                                "move",
                                "sourceDay",
                                day.toString(),
                                "day",
                                day.plusDays(1).toString(),
                                "completed",
                                "false",
                                "_customerOnly",
                                "true",
                                "_choose",
                                "true"));
        return desk.workflows.open(u, "plan_adjust", args);
    }

    Reply repeatPreview(ManagementUser u, Draft d) {
        if (!today().equals(d.day())) return Reply.say("日期已变化，原核对已失效，请按新日期重新办理。");
        if (OaCards.supports(d.tool())
                || StaffCards.supports(d.tool())
                || Workflows.supports(d.tool())
                || d.tool().equals("plan_batch")
                || d.tool().equals("customer_transfer")) return resume(u, d);
        if (DeskTools.supports(d.tool())) return Reply.say("请重新发起操作并核对最新数据。");
        if (d.selection() == null) return prepare(u, d.tool(), d.args());
        if (d.selection().selected().isEmpty()) return picker(u, d);
        return select(u, d, d.selection().selected(), Map.of());
    }

    boolean writable(ManagementUser user, String name) {
        var spec = specs.get(name);
        return spec != null && spec.write() && allowed(user, spec);
    }

    Reply resume(ManagementUser u, Draft d) {
        spec(u, d.tool());
        if (d.flow() != null && d.flow().pending()) return d.flow().open(this, u);
        if (!today().equals(d.day())
                && !d.tool().endsWith("_create")
                && !d.tool().equals("user_invite")) {
            if (d.flow() != null) return d.flow().open(this, u);
            return Reply.say("日期已变化，本次未提交。请按新的日期重新查询后办理。");
        }
        if (DeskTools.supports(d.tool())) {
            var a = new LinkedHashMap<>(d.args());
            a.remove("ready");
            if (StaffCards.supports(d.tool())) return cardAction(u, d, "resume", BatchCards.EMPTY);
            if (OaCards.supports(d.tool())) return desk.oa.act(u, d, "resume", BatchCards.EMPTY);
            if (Workflows.supports(d.tool())) return cardAction(u, d, "resume", BatchCards.EMPTY);
            if (a.containsKey("ref") || d.tool().equals("plan_batch"))
                return cardAction(
                        u,
                        new Draft(d.tool(), a, null, d.day()),
                        "open",
                        new AiInputs.Forms(Map.of()));
            return prepare(u, d.tool(), a);
        }
        if (d.selection() == null) return prepare(u, d.tool(), d.args());
        if (d.selection().batched() && !d.selection().selected().isEmpty())
            return select(u, d, d.selection().selected(), Map.of());
        if (d.tool().equals("plan_delete")
                && !d.selection().ready()
                && !d.selection().selected().isEmpty()
                && LocalDate.now(clock).toString().equals(d.day()))
            return select(u, d, d.selection().selected(), Map.of());
        return refreshTargets(u, d);
    }

    List<Candidate> visibleCandidates(ManagementUser user, String tool, Map<String, String> scope) {
        spec(user, tool);
        spec(
                user,
                tool.startsWith("plan_")
                        ? "plan_list"
                        : tool.startsWith("user_") ? "user_list" : "customer_list");
        return lookup.find(user, tool, scope);
    }

    Reply lookup(ManagementUser u, String tool, Map<String, String> raw) {
        spec(u, tool);

        var args = new LinkedHashMap<>(raw);
        args.remove("id");
        if (tool.startsWith("plan_")) {
            if (args.getOrDefault("targetDate", "").isBlank())
                args.put("targetDate", LocalDate.now(clock).toString());
            businessDate(args.get("targetDate"));
            if (args.containsKey("targetStatus")) flag(args.get("targetStatus"));
        }
        var found = visibleCandidates(u, tool, args);
        var d =
                new Draft(
                        tool,
                        args,
                        null,
                        LocalDate.now(clock).toString(),
                        new Selection(found, List.of(), false));
        var allowed = found.stream().filter(c -> c.blocked() == null).map(Candidate::id).toList();
        if (allowed.size() == 1 && found.size() == 1 && !"choose".equals(args.get("targetMode"))
                || !allowed.isEmpty()
                        && "all".equals(args.get("targetMode"))
                        && allowsMultiple(spec(u, tool))) return select(u, d, allowed, Map.of());
        return picker(u, d);
    }

    private static boolean allowsMultiple(Spec spec) {
        return spec.write() && !spec.name().equals("user_edit");
    }

    Reply picker(ManagementUser u, Draft d) {
        return TargetLookup.picker(d, spec(u, d.tool()).title(), allowsMultiple(spec(u, d.tool())));
    }

    private Reply teamReference(ManagementUser u, Draft d, String text) {
        var q = text.strip().replaceFirst("[。！？?!]+$", "");
        String name = d.args().get("member"), employee = d.args().get("employee");
        if (name == null && employee == null) return null;
        var scope = new LinkedHashMap<>(d.args());
        scope.remove("page");
        var dept = java.util.regex.Pattern.compile("^(.{1,16}(?:组|部|处|科))(?:的|那个|那位)+$").matcher(q);
        if (dept.matches() && name != null) {
            scope.put("team", dept.group(1));
            scope.remove("employee");
        } else if (q.matches("[他她]?(今天|明天|后天|本周|这周)呢?")) {
            if (q.contains("周")) scope.put("period", "weekly");
            else {
                scope.put(
                        "day",
                        LocalDate.now(clock)
                                .plusDays(q.contains("后天") ? 2 : q.contains("明天") ? 1 : 0)
                                .toString());
                scope.put("period", "daily");
            }
        } else if (name != null
                && employee != null
                && q.matches("另(?:一个|一位)(?:" + java.util.regex.Pattern.quote(name) + ")?呢?")) {
            var others =
                    choices(u, "assignee").stream()
                            .filter(
                                    m ->
                                            !employee.equals(m.get("value"))
                                                    && m.get("label")
                                                            .toString()
                                                            .startsWith(name + " · "))
                            .toList();
            scope.remove("employee");
            scope.remove("team");
            if (others.size() == 1)
                scope.put(
                        "team",
                        others.getFirst().get("label").toString().substring(name.length() + 3));
        } else return null;
        return cardAction(
                u, new Draft(d.tool(), scope, null, d.day()), "open", new AiInputs.Forms(Map.of()));
    }

    String assignment(ManagementUser u, Draft d, String text) {
        if (d == null
                || !d.tool().equals("team_plans")
                || !text.matches(".*(?:给[他她]|让[他她]|安排给[他她]).*")) return null;
        if (text.matches(".*(?:不要|不用|不是|别|不要再|另一个|另一位|换成|改成|改给|还是我).*")) return null;
        String employee = d.args().get("employee");
        if (employee != null
                && !employee.equals("all")
                && choices(u, "assignee").stream().anyMatch(m -> employee.equals(m.get("value"))))
            return employee;
        return "请选择员工";
    }

    // Requery exactly one server-selected record, even after cancellation.
    // Never infer a new target from the first row of a list.
    Reply planReference(ManagementUser u, Draft snapshot, boolean undo) {
        String id = snapshot.args().get("id");
        if (snapshot.selection() != null && snapshot.selection().selected().size() == 1)
            id = snapshot.selection().selected().getFirst();
        if (!undo && id == null && snapshot.selection() != null) {
            var visible = visibleCandidates(u, snapshot.tool(), snapshot.args());
            var ids = snapshot.selection().selected();
            var remaining =
                    snapshot.selection().candidates().stream()
                            .filter(
                                    c ->
                                            (ids.isEmpty() || ids.contains(c.id()))
                                                    && visible.contains(c))
                            .toList();
            if (!remaining.isEmpty())
                return new Reply(
                        List.of(text("刚才已取消删除，以下计划仍在列表中。"), TargetLookup.list(remaining)),
                        List.of(),
                        null);
        }
        if (id == null) return Reply.say("之前没有选定唯一的计划，请重新选择。");
        var args = new LinkedHashMap<String, String>();
        args.put("id", id);
        args.put("period", snapshot.args().getOrDefault("period", "daily"));
        if (undo) args.put("completed", "false");
        return prepare(u, undo ? "plan_completion" : "plan_detail", args);
    }

    Reply favoriteReference(ManagementUser user, String ref, boolean statusOnly) {
        spec(user,"customer_detail");
        var row = crm.customer(user,Long.parseLong(ref));
        String name = row.get("customerName").toString();
        if (statusOnly) {
            boolean has = crm.customers(user,name,null,null,null,true).stream()
                    .anyMatch(r -> ref.equals(CardSupport.key(r)));
            return Reply.say("「" + name + "」" + (has ? "已收藏。" : "尚未收藏。"));
        }
        return cardAction(user, new Draft("customer_favorite", Map.of("ref",ref),null,today()),"open",BatchCards.EMPTY);
    }

    Reply transferOwner(ManagementUser user, Draft transfer) {
        var ref = transfer.args().get("ref");
        if (ref == null) return Reply.say("请先选择要查看的客户。");
        spec(user, "customer_detail");
        var row = crm.customer(user, Long.parseLong(ref));
        return Reply.say(
                row.get("customerName")
                        + "当前负责人是"
                        + Objects.toString(row.get("ownerName"), "未设置")
                        + "。");
    }

    Reply readReceipt(ManagementUser user, tools.jackson.databind.JsonNode body, String text) {
        var header = body.path("blocks").path(0);
        if (!"success".equals(header.path("tone").asString(""))) return null;
        var link = header.path("linkedPlan");
        if (link.isObject()
                && text.matches(
                        ".*(?:那通|这通|刚刚|刚才|明天|今天|[一二三四五六七八九十0-9]点).*(?:电话|回访|联系).*(?:谁|哪家|哪个).*")
                && !text.matches(".*(新建|删除|更改|改成|改到).*")) {
            var when = java.time.LocalDateTime.parse(link.path("when").asString());
            var asked = WorkflowLanguage.appointment(text, LocalDate.now(clock));
            var date = WorkflowLanguage.day(text, LocalDate.now(clock));
            if (date != null && !date.equals(when.toLocalDate())
                    || asked != null
                            && !when.equals(java.time.LocalDateTime.parse(asked))
                            && !(text.matches(".*[一二三四五六七八九十0-9]点.*")
                                    && !text.matches(".*(早上|上午|下午|晚上).*")
                                    && when.minusHours(12)
                                            .equals(java.time.LocalDateTime.parse(asked))))
                return Reply.say("刚才保存的联系时间与这个时间不同，请核对计划。");
            spec(user, "plan_detail");
            spec(user, "customer_detail");
            var plan = crm.planItem(CrmService.PlanPeriod.DAILY, user, link.path("id").asLong());
            String id = link.path("customer").asString();
            if (!id.equals(Objects.toString(plan.get("customerId"), "")))
                return Reply.say("关联计划已发生变化，请重新查看。");
            var customer = crm.customer(user, Long.valueOf(id));
            return Reply.say(
                    "刚才保存的 "
                            + when.toString().replace('T', ' ')
                            + " 回电计划，联系对象是"
                            + customer.get("customerName")
                            + "。");
        }
        if (!text.matches(".*(?:刚才|刚刚|刚存|刚建|刚加|刚保存|刚提交).*(?:存|保存|建好|提交|成功|加好|哪几|看一下|看看).*")
                || !text.matches(".*(?:几条|几项|那批|那些|几件).*")) return null;
        var ids =
                body.path("actions")
                        .valueStream()
                        .filter(v -> "dailyPlan.item".equals(v.path("routeKey").asString("")))
                        .map(v -> v.path("params").path("id").asString())
                        .toList();
        if (ids.isEmpty()) return null;
        spec(user, "plan_detail");
        var c = new Cards("刚才保存的每日计划", Cards.Icon.plan, "仅查看，未重复创建");
        var items = new ArrayList<Cards.Item>();
        for (var id : ids) {
            var row = crm.planItem(CrmService.PlanPeriod.DAILY, user, Long.valueOf(id));
            items.add(
                    new Cards.Item(
                            TargetLookup.recordName(row),
                            Objects.toString(row.get("displayDate"), "")
                                    + " · "
                                    + (CardSupport.yes(row.get("completed")) ? "已完成" : "未完成"),
                            List.of(c.detail("dailyPlan.item", id)),
                            List.of()));
        }
        c.list(items, "list", "没有可查看的记录");
        return c.build(null);
    }

    Reply continueCard(ManagementUser u, Draft d, String text) {
        var q = text.strip().replaceFirst("[。！？?!]+$", "");
        if (d.tool().equals("user_invite") && !d.args().containsKey("_staffReview")) {
            var update = StaffLanguage.invitePosition(d, q);
            if (update != null) return prepare(u,d.tool(),update);
        }
        if (d.tool().equals("customer_filter") && d.args().containsKey("_ownerLabel")
                && q.matches("[他她](?:现在)?在哪个(?:部门|组)|[他她]在哪个组呢")
                && allowed(u,specs.get("staff_directory"))) {
            var label = d.args().get("_ownerLabel").split(" · ");
            if (label.length != 2 || label[1].contains("、")) return Reply.say("请明确员工姓名和所属部门。");
            return prepare(u,"staff_directory",Map.of("member",label[0],"department",label[1]));
        }
        if (d.tool().equals("staff_directory") && (d.args().containsKey("department") || d.args().containsKey("_org"))
                && q.matches("(?:他们|这个组|这组|该部门|这个部门)(?:现在)?(?:谁带|谁管|谁负责|负责人是谁)"))
            return cardAction(u,d,"open",BatchCards.EMPTY);
        if (d.tool().equals("plan_list") && today().equals(d.day())
                && q.matches("(?:最[末后]一页|末页)(?:有几条|多少条|有多少条|呢)?"))
            return query(u,spec(u,d.tool()),new LinkedHashMap<>(d.args()),true);
        if (d.tool().equals("plan_create") && q.matches("(?:执行)?人也?换一下|换个执行人"))
            return new Reply(List.of(text("请告诉我新的执行人，原计划草稿已保留。")),List.of(),d);
        if (d.tool().equals("customer_create") && d.flow() == null && d.args().containsKey("name")) {
            var follow = java.util.regex.Pattern.compile("^(?:再|然后)?给(?:他|她|这家客户|这个客户)安排(?:一?个)?(今天|明天|后天)(上午|下午|早上|晚上)?的?(回访|拜访)$").matcher(q);
            if (follow.matches() && writable(u,"plan_create")) {
                var plan = new NextPlan(TaskPlanner.day(follow.group(1),LocalDate.now(clock)),
                        Objects.toString(follow.group(2),"")+follow.group(3),"");
                return CustomerDialogue.attach(prepare(u,d.tool(),d.args()),plan);
            }
        }
        if (d.tool().equals("customer_create") || d.tool().equals("plan_create")) {
            var delta = DraftPatch.parse(d.args(), q);
            if (delta != null
                    && !(d.tool().equals("customer_create") && delta.field().equals("content"))
                    && !(d.tool().equals("plan_create") && delta.field().equals("address"))) {
                var next = delta.apply(d.args());
                if (next == null)
                    return new Reply(List.of(text("没能确定要去掉哪一句，请告诉我备注里的原话。")), List.of(), d);
                return CustomerDialogue.attach(prepare(u, d.tool(), next), d.nextPlan());
            }
        }
        if (d.tool().equals("plan_create") || d.tool().equals("customer_transfer")) {
            var role = d.tool().equals("plan_create") ? "assignee" : "owner";
            var person = d.args().get(role);
            var dept =
                    java.util.regex.Pattern.compile(
                                    "^(.{1,16}(?:组|部|处|科))(?:的|那个|那位)+([一-龥]{2,4})?(?:[，,](?:别弄到|不是|别选|别给).+)?$")
                            .matcher(q);
            if (person != null
                    && dept.matches()
                    && (dept.group(2) == null || person.equals(dept.group(2)))) {
                var next = new LinkedHashMap<>(d.args());
                next.put(role, person + " · " + dept.group(1));
                if (role.equals("assignee")) return prepare(u, d.tool(), next);
                next.remove("newOwner");
                next.remove("ready");
                return cardAction(
                        u,
                        new Draft(d.tool(), next, null, d.day()),
                        "open",
                        new AiInputs.Forms(Map.of()));
            }
        }
        if (d.tool().startsWith("team_") && LocalDate.now(clock).toString().equals(d.day())) {
            var scope = new LinkedHashMap<>(d.args());
            if (q.matches("(?:那)?我(?:自己|个人)?呢")) {
                var personal = new LinkedHashMap<String, String>();
                for (String k : List.of("period", "day", "completed"))
                    if (scope.containsKey(k)) personal.put(k, scope.get(k));
                return prepare(u, "plan_list", personal);
            }
            var person =
                    java.util.regex.Pattern.compile(
                                    "^(?:再|单独|就|只)?(?:看看|看下|看一下|查查)([一-龥]{2,4}?)的?$")
                            .matcher(q);
            boolean remaining =
                    q.matches(
                            "^(?:还有|还剩|哪几件|哪些|有|多少|几件|几条|还|活儿?|事|的|"
                                    + " )*(?:没|未)(?:做|弄|办)?完(?:成)?(?:的)?呢?(?:[？，,"
                                    + " ?]*(?:谁在跟|谁负责|谁跟进))?$");
            if (remaining
                    || q.matches("(?:都)?(?:是谁的|谁在跟|谁负责|谁跟进)")
                    || person.matches()
                            && choices(u, "assignee").stream()
                                    .anyMatch(
                                            m ->
                                                    m.get("label")
                                                            .toString()
                                                            .startsWith(person.group(1) + " · "))) {
                scope.remove("page");
                scope.remove("ambiguous");
                if (remaining) scope.put("completed", "false");
                else if (person.matches()) {
                    scope.remove("employee");
                    scope.put("member", person.group(1));
                }
                return cardAction(
                        u,
                        new Draft("team_plans", scope, null, d.day()),
                        "open",
                        new AiInputs.Forms(Map.of()));
            }
        }
        if (d.tool().equals("customer_filter") && LocalDate.now(clock).toString().equals(d.day())) {
            var scope = new LinkedHashMap<>(d.args());
            scope.remove("page");
            var swap =
                    java.util.regex.Pattern.compile("^(?:换成|换到|改看|换)([一-龥]{2,4}?)的?(?:看看|看下)?$")
                            .matcher(q);
            if (q.matches(
                    "(?:这里面|这里|这些|其中|那)?(?:只看|只要)?(?:我|本人)?(?:已|的)?(?:收藏|星标)(?:了哪些|的|的有哪些|的呢|了哪几家)?"))
                scope.put("favorite", "true");
            else if (q.matches(".*(?:收藏|星标)(?:条件|筛选)?(?:先)?(?:不管|不限|去掉|取消)了?(?:[，,]其他条件照旧)?"))
                scope.put("favorite", "all");
            else if (swap.matches()) {
                scope.remove("ownerId");
                scope.put("owner", swap.group(1));
            } else scope = null;
            if (scope != null)
                return cardAction(
                        u,
                        new Draft(d.tool(), scope, null, d.day()),
                        "open",
                        new AiInputs.Forms(Map.of()));
        }
        if (OaCards.supports(d.tool())) {
            spec(u, d.tool());
            return desk.oa.follow(u, d, text);
        }
        var continuation = desk.workflows.follow(u, d, text);
        if (continuation != null) return continuation;
        if (d.tool().equals("team_plans")) {
            var result = teamReference(u, d, text);
            if (result != null) return result;
        }
        if (d.tool().equals("customer_create")) {
            var fields = CustomerDialogue.correction(d.args(), text);
            if (fields != null)
                return CustomerDialogue.attach(prepare(u, d.tool(), fields), d.nextPlan());
        }
        if (d.page() != null) {
            var response = PlanDialogue.follow(this, u, d, text, LocalDate.now(clock));
            if (response != null) return response;
        }
        if (d.tool().equals("plan_delete") && d.selection() != null) {
            Reply narrowed = narrowDeletion(u, d, text);
            if (narrowed != null) return narrowed;
        }
        if (d.selection() != null) return selectionText(u, d, text);
        if (StaffCards.supports(d.tool())) return null;
        if (!DeskTools.supports(d.tool()) || !LocalDate.now(clock).toString().equals(d.day()))
            return null;
        String query = text.strip().replaceFirst("[。！!]$", "");
        if (d.tool().equals("customer_filter")
                && query.matches("(?:星标|收藏)(?:条件)?(?:先)?(?:不管|不限|去掉)了?(?:[，,]其他条件照旧)?"))
            return cardAction(
                    u,
                    d,
                    "apply",
                    new AiInputs.Forms(Map.of("filters", Map.of("favorite", "all"))));
        if (!d.tool().equals("plan_batch")) return null;
        var a = new LinkedHashMap<>(d.args());
        a.remove("ready");
        var current = new Draft(d.tool(), a, null, d.day());
        int count = Integer.parseInt(a.get("count"));
        var add = java.util.regex.Pattern.compile("^再(?:加|添)(?:个|一条|一项)(.+)$").matcher(query);
        if (add.matches() && count < 20 && !query.matches(".*(今天|明天|后天|下周|计划|客户|账号).*")) {
            String day = a.getOrDefault("day", d.day());
            return cardAction(
                    u,
                    current,
                    "save:" + count,
                    new AiInputs.Forms(Map.of("item", Map.of("name", add.group(1), "day", day))));
        }
        var shift =
                java.util.regex.Pattern.compile(
                                "^(.+?)(?:改到|挪到|移到)((?:上午|下午|晚上)?[一二两三四五六七八九十0-9]+点半?)吧?$")
                        .matcher(query);
        boolean remove = query.matches(".+(?:不用记了|别记了|不记了|去掉吧)");
        if (!shift.matches() && !remove) return null;
        String hint = remove ? query.split("[，,]", 2)[0] : shift.group(1);
        var matched = new ArrayList<Integer>();
        for (int i = 0; i < count; i++) {
            String item = a.get("name" + i);
            if (item.contains(hint)
                    || remove && hint.length() >= 2 && item.contains(hint.substring(0, 2)))
                matched.add(i);
        }
        if (matched.size() != 1)
            return cardAction(u, current, "open", new AiInputs.Forms(Map.of()));
        int i = matched.getFirst();
        if (remove) return cardAction(u, current, "remove:" + i, new AiInputs.Forms(Map.of()));
        String updated = TurnArguments.retime(a.get("name" + i), shift.group(2));
        return cardAction(
                u,
                current,
                "save:" + i,
                new AiInputs.Forms(
                        Map.of("item", Map.of("name", updated, "day", a.get("day" + i)))));
    }

    // Never expand a selection when the user adds an exclusion. Re-read permissions
    // and versions, and discard the old confirmation if the condition is unclear.
    private Reply narrowDeletion(ManagementUser u, Draft d, String text) {
        String q = text.replaceAll("[，,。！？!? ]", "").replaceFirst("^(?:等等|等一下|慢着)", "");
        var selected = d.selection().selected();
        if (!selected.isEmpty() && q.matches("(?:继续|继续办理|继续删除|去核对|开始核对)[吧啊]?"))
            return select(u, d, selected, Map.of());
        if ((q.matches(".*(?:告诉我|看|列|确认|核对).*(?:删|哪几条).*") || q.matches(".*删(?:哪几条|哪些).*"))
                && !q.matches(".*(?:别删|不要删|不用删|不删|别动|保留|留着|排除|除了|除外|不含|不包括).*")) {
            if (selected.isEmpty()) return picker(u, d);
            var chosen =
                    d.selection().candidates().stream()
                            .filter(c -> c.blocked() == null && selected.contains(c.id()))
                            .toList();
            if (chosen.size() != selected.size()
                    || !visibleCandidates(u, d.tool(), d.args()).containsAll(chosen))
                return refreshTargets(u, d);
            var preview =
                    new Draft(
                            d.tool(),
                            d.args(),
                            null,
                            d.day(),
                            new Selection(
                                    d.selection().candidates(),
                                    selected,
                                    false,
                                    d.selection().batched()));
            return new Reply(
                    List.of(
                            text("准备删除以下 " + chosen.size() + " 条计划，目前没有删除任何内容。回复“继续办理”可核对后提交。"),
                            TargetLookup.list(chosen)),
                    List.of(action("cancel", "取消", "secondary", List.of())),
                    preview);
        }
        boolean done =
                q.matches(
                        "(?:已经?|已)?(?:做完|办完|完成|搞定)(?:了)?的(?:计划|事项|那些)?(?:先|都|也)?(?:别删|不要删|不用删|不删|保留|留着)[了吧]*");
        boolean related =
                q.matches(
                        "(?:(?:没做完|未完成)的(?:里面|里)?)?(?:跟|和|与|关联)?客户(?:相关|有关|关联)?的?(?:计划|事项)?(?:也|都|先)?(?:别删|不要删|不用删|不删|保留|留着)[了吧]*");
        if (!done && !related && !q.matches(".*(?:别删|不要删|不用删|不删|别动|保留|留着|排除|除了|除外|不含|不包括).*"))
            return null;
        var args = new LinkedHashMap<>(d.args());
        args.remove("targetMode");
        if (done || q.startsWith("没做完") || q.startsWith("未完成")) args.put("targetStatus", "false");
        if (related) args.put("excludeCustomer", "true");
        var current = visibleCandidates(u, d.tool(), args);
        var before = d.selection().candidates();
        var items =
                current.stream()
                        .filter(
                                c ->
                                        before.contains(c)
                                                && (selected.isEmpty()
                                                        || selected.contains(c.id())))
                        .toList();
        var ids = items.stream().filter(c -> c.blocked() == null).map(Candidate::id).toList();
        var clean =
                new Draft(d.tool(), args, null, d.day(), new Selection(items, List.of(), false));
        var reply =
                !done && !related || ids.isEmpty() || selected.isEmpty()
                        ? picker(u, clean)
                        : select(u, clean, ids, Map.of());
        if (!related) return reply;
        var blocks = new ArrayList<Map<String, Object>>();
        blocks.add(text("关联客户的计划和含有报价、回访等客户线索的计划已先保留。请核对剩余范围。"));
        blocks.addAll(reply.blocks());
        return new Reply(blocks, reply.actions(), reply.draft());
    }

    Reply selectionText(ManagementUser u, Draft d, String text) {
        var result = TargetLookup.match(d, text);
        if (result == null) return null;
        if (text.matches(".*(删|勾|完成|修改).*") && !Objects.equals(TurnIntent.tool(text, d), d.tool()))
            return null;
        if (d.selection().candidates().isEmpty()) return lookup(u, d.tool(), d.args());
        if ((result.size() > 1 && !allowsMultiple(spec(u, d.tool())))
                || result.isEmpty() && d.selection().selected().isEmpty()) {
            var current = visibleCandidates(u, d.tool(), d.args());
            if (!current.equals(d.selection().candidates())) return refreshTargets(u, d);
            return picker(u, d);
        }
        if (result.isEmpty()) return select(u, d, d.selection().selected(), Map.of());
        return select(u, d, result, Map.of());
    }

    private static String rescheduledBody(Map<String, Object> plan, String time) {
        String original = Objects.toString(plan.get("contentHtml"), "");
        if (original.contains("<")) return null;
        String changed = TurnArguments.retime(original, time);
        return changed.length() > 2000 ? null : org.springframework.web.util.HtmlUtils.htmlUnescape(changed);
    }

    Reply select(ManagementUser u, Draft d, List<String> ids, Map<String, String> updated) {
        var spec = spec(u, d.tool());
        if (ids.isEmpty() || (!allowsMultiple(spec) && ids.size() != 1))
            throw new IllegalArgumentException("请选择要办理的记录");
        var chosen =
                d.selection().candidates().stream()
                        .filter(c -> ids.contains(c.id()) && c.blocked() == null)
                        .toList();
        if (chosen.size() != ids.size() || new HashSet<>(ids).size() != ids.size())
            throw new IllegalArgumentException("所选记录已变化，请重新查询");
        var currentCandidates = new HashSet<>(visibleCandidates(u, d.tool(), d.args()));
        if (!currentCandidates.containsAll(chosen)) return refreshTargets(u, d);
        boolean split = chosen.size() > BatchCards.LIMIT;
        var orderedIds = chosen.stream().map(Candidate::id).toList();
        if (split) chosen = BatchOperationService.partition(chosen).current();
        var args = new LinkedHashMap<>(d.args());
        args.putAll(TargetLookup.businessArgs(updated));
        if (d.tool().equals("follow_add"))
            for (String key : List.of("nextAction", "nextActionAt"))
                if ("".equals(args.get(key))) args.remove(key);
        var single = TargetLookup.businessArgs(args);
        single.put("id", chosen.getFirst().id());
        var reply = prepare(u, d.tool(), single, false);

        if (!spec.write()) return reply;
        boolean ready =
                reply.actions().stream().anyMatch(action -> "confirm".equals(action.get("id")));
        if (reply.draft() == null) return reply;
        if (ready && !Objects.equals(reply.draft().version(), chosen.getFirst().version()))
            return refreshTargets(u, d);
        String requestedBody = "plan_edit".equals(d.tool()) ? args.get("content") : null;
        args.putAll(reply.draft().args());
        args.remove("id");
        // Keep the requested time for subsequent batches. Only reviewed bodies may be written.
        var planBodies = new LinkedHashMap<String, String>();
        boolean retime = TurnArguments.timeOnly(requestedBody);
        if (requestedBody != null && ready) {
            if (retime && orderedIds.size() > 1) args.put("content", requestedBody);
            for (var candidate : chosen) {
                String body = reply.draft().args().get("content");
                if (retime && !candidate.equals(chosen.getFirst())) {
                    var detail = crm.planItem(period(args), u, Long.parseLong(candidate.id()));
                    if (!(detail.get("version") instanceof Number version)
                            || version.intValue() != candidate.version()) return refreshTargets(u, d);
                    body = rescheduledBody(detail, requestedBody);
                    if (body == null)
                        return Reply.say("「" + candidate.name() + "」含有格式内容或正文过长，请在详情中修改时间。本批未提交。");
                }
                planBodies.put(candidate.id(), body);
            }
        }
        var selectedDraft =
                new Draft(
                        d.tool(),
                        args,
                        null,
                        d.day(),
                        new Selection(
                                d.selection().candidates(),
                                orderedIds,
                                ready,
                                split || d.selection().batched(),
                                d.selection().finished(),
                                planBodies.isEmpty() ? null : planBodies));
        var excluded =
                d.selection().candidates().stream()
                        .filter(c -> c.blocked() != null)
                        .map(c -> c.label() + "（" + c.blocked() + "）")
                        .toList();
        if (chosen.size() == 1) {
            var blocks = new ArrayList<>(reply.blocks());
            if (!d.tool().equals("user_edit"))
                blocks.addFirst(text("已选 1 条：" + chosen.getFirst().label()));
            if (!excluded.isEmpty()) blocks.add(1, text("已排除：" + String.join("、", excluded)));
            return new Reply(blocks, reply.actions(), selectedDraft.withPage(d.page()));
        }
        var blocks = new ArrayList<Map<String, Object>>();
        blocks.add(
                text(
                        "已选 "
                                + chosen.size()
                                + " 条，"
                                + (ready
                                        ? "请核对后" + spec.title()
                                        : "请补充" + spec.title() + "所需的信息")));
        var facts = new ArrayList<Map<String, Object>>();
        facts.add(fact("当前记录", chosen.size() + " 条" + TargetLookup.entity(d.tool())));
        for (var block : reply.blocks()) {
            if ("facts".equals(block.get("type"))) {
                for (var item : rows(block.get("items")))
                    if (!Set.of("当前记录", "目标记录编号").contains(item.get("label"))) {
                        if (retime && ready && "内容".equals(item.get("label"))) continue;
                        var shared = new LinkedHashMap<>(item);
                        shared.remove("previous");
                        facts.add(shared);
                    }
            }
        }
        if (retime && ready)
            for (var candidate : chosen)
                facts.add(fact(candidate.name(), planBodies.get(candidate.id())));
        blocks.add(block("facts", "操作摘要", Map.of("items", facts)));
        if (d.selection().finished() > 0 || split)
            blocks.add(
                    text(
                            BatchOperationService.summary(
                                    d.selection().finished(),
                                    chosen.size(),
                                    orderedIds.size() - chosen.size())));
        if (split)
            blocks.add(
                    text(
                            "本批仅提交下方列出的 "
                                    + BatchCards.LIMIT
                                    + " 条，剩余 "
                                    + (orderedIds.size() - BatchCards.LIMIT)
                                    + " 条需另行核对。"));
        blocks.add(TargetLookup.list(chosen));
        for (var block : reply.blocks())
            if (Set.of("form", "actions").contains(block.get("type"))) blocks.add(block);
        if (!excluded.isEmpty()) blocks.add(1, text("已排除：" + String.join("、", excluded)));
        return new Reply(
                blocks,
                confirmRemoval(
                        reply.actions(), chosen.size() + " 条" + TargetLookup.entity(d.tool())),
                selectedDraft);
    }

    private static List<Map<String, Object>> confirmRemoval(
            List<Map<String, Object>> actions, String target) {
        return actions.stream()
                .map(
                        a -> {
                            if (!"danger".equals(a.get("style"))) return a;
                            var guarded = new LinkedHashMap<>(a);
                            guarded.put(
                                    "confirm",
                                    Map.of(
                                            "title",
                                            "确认删除「" + target + "」？",
                                            "content",
                                            "确认后将从业务列表中移除所选记录，请核对删除对象和数量。",
                                            "okText",
                                            "确认删除",
                                            "cancelText",
                                            "取消",
                                            "tone",
                                            "error"));
                            return (Map<String, Object>) guarded;
                        })
                .toList();
    }

    private Reply refreshTargets(ManagementUser u, Draft d) {
        var args = new LinkedHashMap<>(d.args());
        args.remove("targetMode");
        spec(u, d.tool());

        var items = visibleCandidates(u, d.tool(), args);
        if (d.selection().batched()) {
            var original = new HashSet<>(d.selection().selected());
            if (original.isEmpty())
                d.selection().candidates().forEach(item -> original.add(item.id()));
            items = items.stream().filter(item -> original.contains(item.id())).toList();
        }
        var fresh =
                picker(
                        u,
                        new Draft(
                                d.tool(),
                                args,
                                null,
                                LocalDate.now(clock).toString(),
                                new Selection(items, List.of(), false, d.selection().batched())));
        var blocks = new ArrayList<>(fresh.blocks());
        blocks.addFirst(status("清单已变化，请重新核对，本次尚未提交。", "warning"));
        return new Reply(blocks, fresh.actions(), fresh.draft());
    }

    Reply resolveCustomer(ManagementUser user, Draft draft, String choice) {
        if (!"customer_create".equals(draft.tool())) throw new IllegalArgumentException("无效的客户选择");
        if (choice.equals("new")) return prepare(user, draft.tool(), draft.args(), true);
        return prepare(user, "customer_detail", Map.of("id", choice));
    }

    private Reply prepare(
            ManagementUser u, String name, Map<String, String> raw, boolean allowDuplicate) {
        Spec s = spec(u, name);
        if (!s.keys().containsAll(raw.keySet())) throw new IllegalArgumentException("参数中含有不支持的字段");
        if (name.equals("system_help")) return help(u, raw.get("topic"));
        var a = new LinkedHashMap<String, String>();
        raw.forEach(
                (k, v) -> {
                    if (v != null && !v.isBlank()) {
                        if (v.length() > 2000) throw new IllegalArgumentException("字段过长");
                        a.put(k, v.strip());
                    }
                });
        if (name.startsWith("plan_"))
            a.put("period", period(a) == PlanPeriod.WEEKLY ? "weekly" : "daily");
        var fields = new ArrayList<Map<String, Object>>();
        var summary = new ArrayList<Map<String, Object>>();
        boolean invite = name.equals("user_invite");
        if (invite) {
            a.putIfAbsent("expiresInDays", "7");
            if (!a.get("expiresInDays").matches("[1-9]|[12][0-9]|30"))
                throw new IllegalArgumentException("入职链接有效期应为 1 至 30 天的整数");
        }
        for (String k : s.keys()) {
            boolean required = s.required().contains(k);
            String v = a.get(k);
            String label = invite && k.equals("name") ? "姓名" : LABELS.get(k);
            if (invite && k.equals("expiresInDays")) {
                summary.add(fact("有效期", v + " 天"));
                continue;
            }
            if ("id".equals(k) && v != null || "department".equals(k)) continue;
            if (v == null && !required) {
                if ((name.endsWith("_create") || name.equals("follow_add")) && !k.equals("day"))
                    summary.add(
                            fact(
                                    label,
                                    switch (k) {
                                        case "owner" -> "未填写（默认本人）";
                                        case "method" -> "未填写（默认拜访）";
                                        case "occurredAt" -> "未填写（提交时记录）";
                                        default -> "未填写";
                                    }));
                continue;
            }
            if (Set.of(
                            "source",
                            "category",
                            "position",
                            "assignee",
                            "priority",
                            "method",
                            "customer",
                            "collaborator",
                            "owner",
                            "partners")
                    .contains(k)) {
                var opts = choices(u, k);
                if (k.equals("position") && a.containsKey("department")) {
                    String dept = a.get("department");
                    opts =
                            opts.stream()
                                    .filter(o -> o.get("label").toString().endsWith(" · " + dept))
                                    .toList();
                    if (opts.isEmpty()) return Reply.say("没有找到「" + dept + "」可用的岗位，请核对部门名称。");
                }
                if (v != null) {
                    var matches =
                            opts.stream()
                                    .filter(
                                            o ->
                                                    v.equals(o.get("value"))
                                                            || o.get("label").toString().equals(v)
                                                            || o.get("label")
                                                                    .toString()
                                                                    .startsWith(v + " · "))
                                    .toList();
                    if (matches.size() == 1) {
                        a.put(k, matches.getFirst().get("value").toString());
                        summary.add(
                                fact(
                                        k.equals("position") ? "岗位 · 部门" : label,
                                        matches.getFirst().get("label")));
                        continue;
                    }
                    if (!matches.isEmpty()) opts = matches;
                }
                if (!k.equals("assignee")) a.remove(k);
                if (opts.isEmpty())
                    throw new IllegalArgumentException(
                            "当前没有可选的" + LABELS.getOrDefault(k, DeskTools.label(k)));
                fields.add(
                        Map.of(
                                "key",
                                k,
                                "label",
                                label,
                                "kind",
                                "select",
                                "required",
                                true,
                                "options",
                                opts,
                                "appearance",
                                "rows"));
            } else if (v == null)
                fields.add(
                        Map.of(
                                "key",
                                k,
                                "kind",
                                k.equals("phone")
                                        ? "tel"
                                        : k.equals("content") ? "textarea" : "text",
                                "label",
                                label,
                                "required",
                                true));
            else
                summary.add(
                        fact(
                                label,
                                switch (k) {
                                    case "content" -> name.equals("follow_add") && (v.startsWith("{") || v.startsWith("["))
                                            ? "原文「" + v + "」" : v;
                                    case "period" -> v.equals("weekly") ? "每周" : "每日";
                                    case "occurredAt", "nextActionAt" -> v.replace('T', ' ');
                                    case "phone" -> v.replaceAll("(?<=.{3}).(?=.{4})", "*");
                                    case "completed" -> flag(v) ? "已完成" : "未完成";
                                    default -> v;
                                }));
        }
        var day = LocalDate.now(clock);
        if ((name.equals("plan_create") || name.equals("plan_edit"))
                && a.containsKey("day")
                && (period(a) == PlanPeriod.WEEKLY || businessDate(a.get("day")).isBefore(day))
                && !start(period(a), businessDate(a.get("day"))).equals(start(period(a), day))) {
            var actions =
                    List.of(
                            action(
                                    "currentDate",
                                    "改建到" + (period(a) == PlanPeriod.WEEKLY ? "本周" : "今天"),
                                    "primary",
                                    List.of()),
                            action("cancel", "取消", "secondary", List.of()));
            return new Reply(
                    List.of(text("每日计划日期请选择今天或以后，每周计划请选择本周。"), buttons(actions)),
                    actions,
                    new Draft(name, a, null, day.toString()));
        }
        if (!fields.isEmpty())
            summary.removeIf(item -> item.get("value").toString().startsWith("未填写"));
        if (fields.isEmpty() && !s.write()) return query(u, s, a);
        if (fields.isEmpty()
                && name.equals("customer_create")
                && !allowDuplicate
                && allowed(u, specs.get("customer_list"))) {
            var same =
                    crm.customers(u, a.get("name"), null, null, null, null).stream()
                            .filter(r -> a.get("name").equals(r.get("customerName")))
                            .toList();
            if (!same.isEmpty()) {
                var choices = new ArrayList<Map<String, Object>>();
                for (var r : same)
                    choices.add(
                            option(
                                    r.get("id"),
                                    r.get("customerName")
                                            + " · "
                                            + r.get("customerNo")
                                            + " · "
                                            + r.get("ownerName")));
                choices.add(option("new", "新建独立的同名客户"));
                var field =
                        Map.of(
                                "key",
                                "customerChoice",
                                "kind",
                                "select",
                                "label",
                                "选择客户",
                                "required",
                                true,
                                "appearance",
                                "rows",
                                "options",
                                choices);
                var form =
                        block("form", "同名客户", Map.of("fields", List.of(field), "values", Map.of()));
                var acts =
                        List.of(
                                action(
                                        "resolve",
                                        "继续",
                                        "primary",
                                        List.of(form.get("id").toString())),
                                action("cancel", "取消", "secondary", List.of()));
                return new Reply(
                        List.of(text("已有同名客户，请选择查看已有档案或另建一份。"), form, buttons(acts)),
                        acts,
                        new Draft(name, a, null, day.toString()));
            }
        }
        if (name.endsWith("_edit")
                && fields.isEmpty()
                && a.keySet().stream().allMatch(k -> Set.of("id", "period").contains(k))) {
            var current = target(u, name, a);
            var cancel = action("cancel", "取消", "secondary", List.of());
            return new Reply(
                    List.of(
                            text("已找到「" + TargetLookup.recordName(current) + "」，请说明要修改的内容。"),
                            buttons(List.of(cancel))),
                    List.of(cancel),
                    new Draft(name, a, null, day.toString()));
        }
        if (name.equals("user_invite") || name.equals("user_delete"))
            summary.add(fact("目标公司", u.companyName()));
        if (invite) summary.add(fact("下一步", "新人通过链接填写资料并提交后才会创建账号，之后才能指派计划"));
        if (name.equals("plan_create") && !a.containsKey("day"))
            summary.add(fact("业务日期", start(period(a), day)));
        if (name.equals("user_delete")) summary.add(fact("影响", "解除该员工与本公司的关系并移除本公司权限"));
        if (name.equals("plan_delete")) summary.add(fact("影响", "该计划项将从计划列表中移除"));
        var blocks = new ArrayList<Map<String, Object>>();
        if (name.equals("user_invite") || name.equals("user_edit")) {
            blocks.add(
                    block(
                            "heading",
                            s.title(),
                            Map.of(
                                    "title",
                                    s.title(),
                                    "subtitle",
                                    invite
                                            ? (fields.isEmpty() ? "请核对入职信息" : "请补充姓名并选择所属部门的岗位")
                                            : (fields.isEmpty() ? "请核对后提交" : "请补充员工资料"),
                                    "icon",
                                    "employee")));
        } else
            blocks.add(text(fields.isEmpty() ? "请核对后" + s.title() : "请补充" + s.title() + "所需的信息。"));
        var current = fields.isEmpty() ? target(u, name, a) : Map.<String, Object>of();
        if (!current.isEmpty() && name.startsWith("plan_")) {
            String permission =
                    switch (name) {
                        case "plan_edit" -> "canEdit";
                        case "plan_delete" -> "canDelete";
                        case "plan_completion" -> "canComplete";
                        default -> null;
                    };
            if (permission != null && !Boolean.TRUE.equals(current.get(permission)))
                throw new ManagementException(HttpStatus.FORBIDDEN, "当前身份或计划状态不允许此操作");
        }
        if (name.equals("user_invite") && fields.isEmpty()) {
            a.put("_staffReview", sys.staffReview(u, null, number(a.get("position")), null, false));
        }
        if ((name.equals("user_edit") || name.equals("user_delete")) && !current.isEmpty()) {
            if (CardSupport.mine(u, current.get("id"))
                    || CardSupport.yes(current.get("companyAdmin"))
                    || !"COMPANY_USER".equals(current.get("userType")))
                return Reply.say("不能通过助手修改或删除当前登录账号及管理员账号。");
            if (name.equals("user_edit")) {
                var keys = Map.of("名称", "displayName", "联系电话", "phone", "邮箱", "email");
                summary.replaceAll(
                        item -> {
                            String field = keys.get(item.get("label"));
                            if (field == null) return item;
                            var updated = new LinkedHashMap<>(item);
                            updated.put(
                                    "previous",
                                    field.equals("phone")
                                            ? Objects.toString(current.get(field), "未填写")
                                                    .replaceAll("(?<=.{3}).(?=.{4})", "*")
                                            : Objects.toString(current.get(field), "未填写"));
                            return updated;
                        });
            }
        }
        if (name.equals("plan_edit")
                && !current.isEmpty()
                && TurnArguments.timeOnly(a.get("content"))) {
            String changed = rescheduledBody(current, a.get("content"));
            if (changed == null)
                return Reply.say("这条计划含有格式内容或正文过长，请在计划详情里修改时间，以保留原文。");
            a.put("content", changed);
            summary.replaceAll(item -> "内容".equals(item.get("label")) ? fact("内容", changed) : item);
        }
        if (name.equals("plan_completion")
                && a.containsKey("completed")
                && current.containsKey("completed")) {
            boolean wasComplete =
                    Boolean.TRUE.equals(current.get("completed"))
                            || current.get("completed") instanceof Number n && n.intValue() != 0;
            summary.replaceAll(
                    item ->
                            "完成状态".equals(item.get("label"))
                                    ? Map.of(
                                            "label",
                                            "完成状态",
                                            "previous",
                                            wasComplete ? "已完成" : "未完成",
                                            "value",
                                            item.get("value"))
                                    : item);
        }
        for (String k : List.of("name", "customerName", "displayName"))
            if (current.get(k) != null) summary.addFirst(fact("当前记录", current.get(k)));
        if (name.equals("user_edit") && !current.isEmpty()) {
            summary.add(
                    1,
                    fact(
                            "所在岗位",
                            Objects.toString(current.get("departmentName"), "未分部门")
                                    + " · "
                                    + Objects.toString(current.get("positionName"), "未分配")));
            var phone = Objects.toString(current.get("phone"), "");
            if (phone.length() >= 4)
                summary.add(2, fact("手机尾号", phone.substring(phone.length() - 4)));
        }
        if (!summary.isEmpty()) blocks.add(block("facts", "操作摘要", Map.of("items", summary)));
        List<Map<String, Object>> actions;
        if (fields.isEmpty()) {
            actions =
                    List.of(
                            action(
                                    "confirm",
                                    invite ? "生成入职链接" : "确认提交",
                                    name.endsWith("delete") ? "danger" : "primary",
                                    List.of()),
                            action("cancel", "取消", "secondary", List.of()));
        } else {
            var form = block("form", "请补充资料", Map.of("fields", fields, "values", Map.of()));
            blocks.add(form);
            actions =
                    List.of(
                            action("fill", "提交资料", "primary", List.of(form.get("id").toString())),
                            action("cancel", "取消", "secondary", List.of()));
        }
        blocks.add(buttons(actions));
        if (name.endsWith("_delete"))
            actions = confirmRemoval(actions, TargetLookup.recordName(current));
        if (fields.isEmpty() && (name.equals("user_invite") || name.equals("user_edit"))) {
            var action = new LinkedHashMap<>(actions.getFirst());
            action.put(
                    "confirm",
                    Map.of(
                            "title",
                            invite ? "生成入职链接？" : s.title() + "？",
                            "content",
                            name.equals("user_invite")
                                    ? "仅为「" + a.get("name") + "」生成入职链接，不会直接创建用户。"
                                    : "将更新员工资料，修改手机号会改变登录账号。",
                            "okText",
                            invite ? "确认生成" : "确认修改",
                            "cancelText",
                            "取消",
                            "tone",
                            "warning"));
            actions = List.of(action, actions.getLast());
        }
        var commands = new ArrayList<>(actions);
        commands.add(action("resume", "继续这份草稿", "secondary", List.of()));
        return new Reply(
                blocks,
                commands,
                new Draft(
                        name,
                        a,
                        current.get("version") instanceof Number n ? n.intValue() : null,
                        day.toString()));
    }

    private Reply query(ManagementUser u, Spec s, Map<String, String> a) {
        return query(u,s,a,false);
    }

    private Reply query(ManagementUser u, Spec s, Map<String,String> a, boolean lastPage) {
        int page;
        try {
            page = Math.max(1, Integer.parseInt(a.getOrDefault("page", "1")));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("请提供有效的页码");
        }
        List<Map<String, Object>> data;
        Long id = number(a.get("id"));
        String[] keys;
        int size = 20;
        long total;
        switch (s.name()) {
            case "plan_list" -> {
                var p = period(a);
                var day =
                        start(
                                p,
                                LocalDate.parse(
                                        a.getOrDefault("day", LocalDate.now(clock).toString())));
                a.put("day", day.toString());
                var result =
                        crm.planItems(
                                p,
                                u,
                                day.getYear(),
                                day.getMonthValue(),
                                page,
                                size,
                                u.id(),
                                day,
                                a.containsKey("completed") ? flag(a.get("completed")) : null);
                data = rows(result.get("items"));
                total = ((Number) result.get("total")).longValue();
                if (a.containsKey("keyword")) {
                    var matching = new ArrayList<Map<String, Object>>();
                    for (int i = 1; ; i++) {
                        var block =
                                crm.planItems(
                                        p,
                                        u,
                                        day.getYear(),
                                        day.getMonthValue(),
                                        i,
                                        100,
                                        u.id(),
                                        day,
                                        a.containsKey("completed")
                                                ? flag(a.get("completed"))
                                                : null);
                        var records = rows(block.get("items"));
                        for (var r : records)
                            if (TargetLookup.recordName(r).contains(a.get("keyword")))
                                matching.add(r);
                        if (records.isEmpty()
                                || i * 100L >= ((Number) block.get("total")).longValue()) break;
                    }
                    total = matching.size();
                    data = matching.stream().skip((long) (page - 1) * size).limit(size).toList();
                }
                if (lastPage) {
                    long last = Math.max(1,(total + size - 1) / size);
                    long count = total - (last - 1) * size;
                    return Reply.say("共 " + total + " 条计划，每页 " + size + " 条，最后一页（第 " + last + " 页）有 " + count + " 条。");
                }
                keys = new String[] {"id", "name", "displayDate", "completed"};
            }
            case "plan_detail" -> {
                data = List.of(target(u, s.name(), a));
                total = 1;
                keys = new String[] {"id", "name", "displayDate", "completed", "remark"};
            }
            case "customer_detail" -> {
                data = List.of(target(u, s.name(), a));
                total = 1;
                keys =
                        new String[] {
                            "id",
                            "customerName",
                            "customerNo",
                            "source",
                            "categoryName",
                            "ownerName"
                        };
            }
            default -> {
                data =
                        switch (s.name()) {
                            case "customer_list" ->
                                    crm.customers(u, a.get("keyword"), null, null, null, null);
                            case "user_list" -> sys.listUsers(u, u.companyId(), a.get("keyword"));
                            case "follow_list" -> crm.followups(u, id);
                            default -> throw new IllegalArgumentException("未知查询");
                        };
                keys =
                        switch (s.name()) {
                            case "customer_list" ->
                                    new String[] {"id", "customerName", "ownerName"};
                            case "user_list" ->
                                    new String[] {
                                        "id", "displayName", "departmentName", "positionName"
                                    };
                            default ->
                                    data.stream()
                                                    .anyMatch(
                                                            row ->
                                                                    row.get("customerFeedback")
                                                                                    != null
                                                                            && !row.get(
                                                                                            "customerFeedback")
                                                                                    .toString()
                                                                                    .isBlank())
                                            ? new String[] {
                                                "occurredAt", "content", "customerFeedback"
                                            }
                                            : new String[] {"occurredAt", "content"};
                        };
                total = data.size();
                data = data.stream().skip((long) (page - 1) * size).limit(size).toList();
            }
        }
        var labels =
                Map.ofEntries(
                        Map.entry("id", "编号"),
                        Map.entry("name", "计划名称"),
                        Map.entry("displayDate", "日期"),
                        Map.entry("completed", "状态"),
                        Map.entry("remark", "备注"),
                        Map.entry("customerName", "客户名称"),
                        Map.entry("customerNo", "客户编号"),
                        Map.entry("source", "来源"),
                        Map.entry("categoryName", "分类"),
                        Map.entry("ownerName", "负责人"),
                        Map.entry("displayName", "姓名"),
                        Map.entry("positionName", "岗位"),
                        Map.entry("departmentName", "部门"),
                        Map.entry("occurredAt", "跟进时间"),
                        Map.entry("customerFeedback", "客户反馈"),
                        Map.entry("content", "跟进内容"));
        var navigation = new ArrayList<Map<String, Object>>();
        var resultRows =
                data.stream()
                        .map(
                                r -> {
                                    var cells = new LinkedHashMap<String, String>();
                                    for (String k : keys) {
                                        Object v = r.get(k);
                                        cells.put(
                                                k,
                                                k.equals("completed")
                                                        ? (Boolean.TRUE.equals(v)
                                                                        || "1"
                                                                                .equals(
                                                                                        String
                                                                                                .valueOf(
                                                                                                        v))
                                                                ? "已完成"
                                                                : "未完成")
                                                        : k.equals("occurredAt")
                                                                ? Objects.toString(v, "—")
                                                                        .replace('T', ' ')
                                                                : Objects.toString(v, "—"));
                                    }
                                    String recordId = r.get("id").toString();
                                    String route =
                                            s.name().startsWith("plan_")
                                                    ? (period(a) == PlanPeriod.DAILY
                                                            ? "dailyPlan.item"
                                                            : "weeklyPlan.item")
                                                    : s.name().startsWith("customer_")
                                                            ? "customer.detail"
                                                            : null;
                                    if (route == null)
                                        return Map.of("id", recordId, "cells", cells);
                                    String actionId = "view_" + recordId;
                                    navigation.add(
                                            Map.of(
                                                    "id",
                                                    actionId,
                                                    "kind",
                                                    "navigate",
                                                    "routeKey",
                                                    route,
                                                    "params",
                                                    Map.of("id", recordId),
                                                    "label",
                                                    "查看详情"));
                                    return Map.of(
                                            "id",
                                            recordId,
                                            "cells",
                                            cells,
                                            "actionIds",
                                            List.of(actionId));
                                })
                        .toList();
        var table =
                block(
                        "records",
                        "查询结果",
                        Map.of(
                                "columns",
                                Arrays.stream(keys)
                                        .map(k -> Map.of("key", k, "label", labels.get(k)))
                                        .toList(),
                                "rows",
                                resultRows,
                                "emptyText",
                                "没有符合条件的记录"));
        if (data.size() > 5) table.put("previewRows", 5);
        // Preserve which business entity a follow-up refers to, including an empty/ambiguous
        // result.
        String entity = s.name().startsWith("follow_") ? "customer" : s.name().split("_")[0];
        String reference =
                s.name().equals("follow_list")
                        ? a.get("id")
                        : total == 1 && data.size() == 1
                                ? data.getFirst().get("id").toString()
                                : "";
        table.put(
                "recordRef",
                Map.of(
                        "entity",
                        entity,
                        "recordId",
                        reference,
                        "list",
                        s.name().endsWith("_list") && !s.name().startsWith("follow_"),
                        "period",
                        a.getOrDefault("period", "")));

        PlanPage snapshot =
                s.name().equals("plan_list")
                        ? new PlanPage(
                                a.get("day"),
                                a.get("period"),
                                data.stream().map(r -> r.get("id").toString()).toList(),
                                null)
                        : null;
        if (s.name().equals("customer_list"))
            a.put("_shown", BatchCards.join(data.stream().map(CardSupport::key).toList()));
        if ((long) page * size < total) {
            var next = new LinkedHashMap<>(a);
            next.put("page", Integer.toString(page + 1));
            var acts = List.of(action("more", "下一页", "secondary", List.of()));
            navigation.addAll(acts);
            return new Reply(
                    List.of(table, buttons(acts)),
                    navigation,
                    new Draft(s.name(), next, null, LocalDate.now(clock).toString())
                            .withPage(snapshot));
        }
        var filters =
                Set.of("plan_list", "customer_list", "user_list").contains(s.name())
                        ? new Draft(s.name(), Map.copyOf(a), null, LocalDate.now(clock).toString())
                                .withPage(snapshot)
                        : null;
        if (resultRows.isEmpty() && s.name().equals("plan_list")) {
            var weekly = period(a) == PlanPeriod.WEEKLY;
            var suggestions = new ArrayList<Map<String, Object>>();
            if (allowed(u, specs.get("plan_create")))
                suggestions.add(
                        Map.of(
                                "id",
                                "create",
                                "kind",
                                "compose",
                                "label",
                                "创建计划",
                                "text",
                                weekly ? "帮我建一条每周计划" : "帮我建一条每日计划"));
            suggestions.add(
                    Map.of(
                            "id",
                            "range",
                            "kind",
                            "compose",
                            "label",
                            weekly ? "查每日计划" : "查每周计划",
                            "text",
                            weekly ? "查询我的每日计划" : "查询我的每周计划"));
            return new Reply(List.of(table, buttons(suggestions)), suggestions, filters);
        }
        return new Reply(List.of(table), navigation, filters);
    }

    Reply useCurrentDate(ManagementUser u, Draft draft) {
        var args = new LinkedHashMap<>(draft.args());
        args.put("day", start(period(args), LocalDate.now(clock)).toString());
        return draft.selection() == null
                ? prepare(u, draft.tool(), args)
                : select(u, draft, draft.selection().selected(), Map.of("day", args.get("day")));
    }

    Reply commit(ManagementUser u, Draft d) {
        if (d.flow() != null && d.flow().pending()) throw new IllegalArgumentException("请先核对当前步骤");
        var result = commitOne(u, d);
        return d.flow() == null ? result : d.flow().advance(d, result);
    }

    private Reply commitOne(ManagementUser u, Draft d) {
        Spec s = spec(u, d.tool());
        if (DeskTools.supports(d.tool()))
            return cardAction(u, d, "confirm", new AiInputs.Forms(Map.of()));
        if (!s.write()) throw new IllegalArgumentException("当前操作无需确认");
        if (d.selection() != null) {
            var selection = d.selection();
            if (!selection.ready() || selection.selected().isEmpty())
                throw new IllegalArgumentException("请先选择并核对记录");
            if (!LocalDate.now(clock).toString().equals(d.day()))
                throw new ManagementException(HttpStatus.CONFLICT, "预览已跨天，请重新查询");

            var current = visibleCandidates(u, d.tool(), d.args());
            var matches = new HashMap<String, Candidate>();
            current.forEach(c -> matches.put(c.id(), c));
            var selected =
                    selection.candidates().stream()
                            .filter(c -> selection.selected().contains(c.id()))
                            .toList();
            if (("all".equals(d.args().get("targetMode"))
                            && !new HashSet<>(current)
                                    .equals(new HashSet<>(selection.candidates())))
                    || selected.size() != selection.selected().size()
                    || selected.stream().anyMatch(c -> !c.equals(matches.get(c.id()))))
                return refreshTargets(u, d);
            // The caller holds the conversation transaction. A concurrent conflict must roll it all
            // back.
            var batch = BatchOperationService.partition(selected);
            var remaining = batch.remaining();
            selected = batch.current();
            var results = new ArrayList<OperationResult>();
            Reply receipt = null;
            for (var c : selected.stream().sorted(Comparator.comparing(Candidate::id)).toList()) {
                var params = TargetLookup.businessArgs(d.args());
                params.put("id", c.id());
                if ("plan_edit".equals(d.tool()) && params.containsKey("content")) {
                    var bodies = selection.planBodies();
                    if (bodies == null || !bodies.containsKey(c.id()))
                        throw new ManagementException(HttpStatus.CONFLICT, "计划正文尚未逐项核对，请重新发起修改");
                    params.put("content", bodies.get(c.id()));
                }
                var result = commit(u, new Draft(d.tool(), params, c.version(), d.day()));
                receipt = result;
                results.add(OperationResult.from(c, d.tool(), result));
                // The saved follow-up may offer a separate scheduling task. A refreshed
                // preview of the original operation still signals a conflict.
                if (result.draft() != null
                        && !(d.tool().equals("follow_add")
                                && result.draft().tool().equals("follow_schedule")
                                && "saved".equals(result.draft().args().get("_step"))))
                    throw new ManagementException(HttpStatus.CONFLICT, "记录已变化，整批未提交，请重新查询");
            }
            if (!remaining.isEmpty()) {
                var params = new LinkedHashMap<>(d.args());
                params.remove("targetMode");
                var next =
                        new Selection(
                                remaining,
                                remaining.stream().map(Candidate::id).toList(),
                                false,
                                true,
                                selection.finished() + selected.size());
                var actions =
                        List.of(
                                action("resume", "核对下一批", "primary", List.of()),
                                action("cancel", "结束办理", "secondary", List.of()));
                return new Reply(
                        List.of(
                                status(
                                        "本批已完成 "
                                                + selected.size()
                                                + " 条，剩余 "
                                                + remaining.size()
                                                + " 条尚未提交",
                                        "success"),
                                BatchOperationService.progress(
                                        selection.finished() + selected.size(),
                                        selection.finished() + selected.size() + remaining.size()),
                                OperationResult.table(results),
                                buttons(actions)),
                        actions,
                        new Draft(d.tool(), params, null, d.day(), next));
            }
            if (selected.size() == 1) return receipt;
            return new Reply(
                    List.of(
                            status("已完成：" + s.title() + "，共 " + selected.size() + " 条", "success"),
                            OperationResult.table(results)),
                    List.of(),
                    null);
        }
        var a = d.args();
        long id = a.containsKey("id") ? Long.parseLong(a.get("id")) : 0;
        var old = target(u, s.name(), a);
        if (d.version() != null
                && (!(old.get("version") instanceof Number n) || n.intValue() != d.version())) {
            var updated = prepare(u, d.tool(), d.args());
            var blocks = new ArrayList<>(updated.blocks());
            blocks.addFirst(status("记录已变化，请核对最新资料后再提交。", "warning"));
            return new Reply(blocks, updated.actions(), updated.draft());
        }
        if (!LocalDate.now(clock).toString().equals(d.day()))
            throw new ManagementException(HttpStatus.CONFLICT, "预览已跨天，请重新准备");
        if (s.name().equals("user_invite")
                && !sys.staffReview(u, null, number(a.get("position")), null, true)
                        .equals(a.get("_staffReview")))
            throw new ManagementException(HttpStatus.CONFLICT, "岗位或权限已变化，请重新核对");
        if (s.name().equals("user_edit") || s.name().equals("user_delete"))
            sys.staffReview(u, id, null, null, true);
        switch (s.name()) {
            case "plan_create", "plan_edit" -> {
                var in =
                        new DailyPlanItemInput(
                                value(a, "name", old, "name"),
                                value(a, "priority", old, "priority"),
                                a.containsKey("content")
                                        ? org.springframework.web.util.HtmlUtils.htmlEscape(
                                                a.get("content"))
                                        : (String) old.get("contentHtml"),
                                a.containsKey("customer")
                                        ? number(a.get("customer"))
                                        : longValue(old, "customerId"),
                                a.containsKey("collaborator")
                                        ? number(a.get("collaborator"))
                                        : longValue(old, "collaboratorUserId"),
                                value(a, "remark", old, "remark"),
                                d.version(),
                                a.containsKey("assignee")
                                        ? number(a.get("assignee"))
                                        : longValue(old, "assigneeUserId"),
                                null,
                                a.containsKey("day") ? businessDate(a.get("day")) : null);
                if (id == 0)
                    id = ((Number) crm.addPlanItem(period(a), u, in).get("id")).longValue();
                else crm.updatePlanItem(period(a), u, id, in);
            }
            case "plan_delete" -> crm.deletePlanItem(period(a), u, id, d.version());
            case "plan_completion" ->
                    crm.completePlanItem(period(a), u, id, flag(a.get("completed")), d.version());
            case "customer_create", "customer_edit" -> {
                var in =
                        new CustomerInput(
                                value(a, "name", old, "customerName"),
                                value(a, "phone", old, "phone"),
                                value(a, "address", old, "address"),
                                value(a, "source", old, "source"),
                                a.containsKey("category")
                                        ? number(a.get("category"))
                                        : longValue(old, "categoryId"),
                                number(a.get("owner")),
                                a.containsKey("partners")
                                        ? List.of(number(a.get("partners")))
                                        : null,
                                value(a, "remark", old, "remark"),
                                d.version());
                id = ((Number) crm.saveCustomer(u, id == 0 ? null : id, in).get("id")).longValue();
            }
            case "follow_add" ->
                    id =
                            crm.addFollowup(
                                    u,
                                    id,
                                    new FollowupInput(
                                            a.get("occurredAt"),
                                            a.get("method"),
                                            a.get("content"),
                                            a.get("feedback"),
                                            a.get("quoteSummary"),
                                            a.containsKey("quoteAmount")
                                                    ? new java.math.BigDecimal(a.get("quoteAmount"))
                                                    : null,
                                            a.get("commitment"),
                                            a.get("nextAction"),
                                            a.get("nextActionAt")));
            case "user_invite" -> {
                return inviteEmployee(u, a);
            }
            case "user_edit" ->
                    sys.updateUser(
                            u,
                            id,
                            new UserUpdate(
                                    value(a, "name", old, "displayName"),
                                    value(a, "phone", old, "phone"),
                                    value(a, "email", old, "email"),
                                    (String) old.get("status"),
                                    null,
                                    d.version()));
            case "user_delete" -> sys.deleteUser(u, id, u.companyId(), d.version());
            default -> throw new IllegalArgumentException("未知操作");
        }
        var details = new ArrayList<Map<String, Object>>();
        details.add(fact("记录编号", id));
        details.add(
                fact(
                        "办理时间",
                        LocalDateTime.now(clock)
                                .format(
                                        java.time.format.DateTimeFormatter.ofPattern(
                                                "yyyy-MM-dd HH:mm"))));
        String subject = a.getOrDefault("name", old.isEmpty() ? "" : TargetLookup.recordName(old));
        if (!subject.isBlank() && !"记录".equals(subject)) details.add(fact("名称", subject));
        if (s.name().startsWith("plan_")) {
            if (a.containsKey("day")) details.add(fact("业务日期", a.get("day")));
            if (s.name().equals("plan_completion"))
                details.add(fact("当前状态", flag(a.get("completed")) ? "已完成" : "未完成"));
        }
        var blocks =
                new ArrayList<>(
                        List.of(
                                status("已完成：" + s.title(), "success"),
                                block("facts", "业务回执", Map.of("items", details))));
        if (Set.of("customer_create", "customer_edit", "follow_add").contains(s.name())) {
            var customerId = s.name().equals("follow_add") ? a.get("id") : Long.toString(id);
            String customerName =
                    s.name().equals("customer_create")
                            ? a.get("name")
                            : Objects.toString(
                                    a.get("name"), Objects.toString(old.get("customerName"), ""));
            blocks.getFirst()
                    .put(
                            "recordRef",
                            Map.of(
                                    "entity",
                                    "customer",
                                    "recordId",
                                    customerId,
                                    "name",
                                    customerName,
                                    "period",
                                    ""));
        }
        if (s.name().equals("customer_create") && d.nextPlan() != null)
            return CustomerDialogue.next(blocks, d, id);
        var acts = new ArrayList<Map<String, Object>>();
        if (s.name().startsWith("plan_") && allowed(u, specs.get("plan_list"))) {
            boolean daily = period(a) == PlanPeriod.DAILY;
            if (!s.name().endsWith("delete"))
                acts.add(
                        Map.of(
                                "id",
                                "view",
                                "kind",
                                "navigate",
                                "routeKey",
                                daily ? "dailyPlan.item" : "weeklyPlan.item",
                                "params",
                                Map.of("id", String.valueOf(id)),
                                "label",
                                "查看详情"));
            acts.add(
                    compose(
                            "plans",
                            daily ? "查今日待办" : "查本周计划",
                            daily ? "我今天还有哪些事情没做完？" : "我本周有哪些计划？"));
        } else if (Set.of("customer_create", "customer_edit", "follow_add").contains(s.name())
                && allowed(u, specs.get("customer_list"))) {
            String ref = s.name().equals("follow_add") ? a.get("id") : Long.toString(id);
            acts.add(
                    Map.of(
                            "id",
                            "view",
                            "kind",
                            "navigate",
                            "routeKey",
                            "customer.detail",
                            "params",
                            Map.of("id", ref),
                            "label",
                            "查看客户"));
            if (allowed(u, specs.get("follow_list")) && !subject.isBlank() && !"记录".equals(subject))
                acts.add(compose("follow", "查最近跟进", "帮我查看客户「" + subject + "」最近的跟进记录。"));
        }
        Draft next = null;
        if (s.name().equals("follow_add")
                && Workflows.allowed(u, "follow_schedule")
                && CardSupport.mine(u, old.get("ownerUserId"))) {
            next =
                    FollowActions.afterSave(
                            a.get("id"),
                            Objects.toString(old.get("customerName"), ""),
                            id,
                            LocalDate.now(clock),
                            a.get("nextActionAt"));
            acts.addFirst(action("schedule", "安排回访", "primary", List.of()));
        }
        if (!acts.isEmpty()) blocks.add(buttons(acts));
        return new Reply(blocks, acts, next);
    }

    private Reply inviteEmployee(ManagementUser user, Map<String, String> args) {
        Long position = number(args.get("position"));
        // Bind the department to the reviewed position, never to a model-supplied identifier.
        var job =
                sys.listPositions(user, user.companyId(), null).stream()
                        .filter(row -> position.equals(longValue(row, "id")))
                        .findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("岗位已不可用，请重新选择"));
        var invite =
                onboarding.createInvitation(
                        user,
                        new OnboardingInvitationCreate(
                                args.get("name"),
                                longValue(job, "orgUnitId"),
                                position,
                                Integer.valueOf(args.get("expiresInDays"))));
        // The bearer token must never enter the conversation, model context or usage logs.
        var copy =
                Map.<String, Object>of(
                        "id",
                        "copyInvitation",
                        "kind",
                        "navigate",
                        "routeKey",
                        "onboarding.copy",
                        "params",
                        Map.of("id", invite.get("id").toString()),
                        "label",
                        "复制入职链接");
        var actions = List.of(copy);
        var facts =
                List.of(
                        fact("姓名", args.get("name")),
                        fact("部门", job.get("orgName")),
                        fact("岗位", job.get("positionName")),
                        fact("有效期", invite.get("expiresInDays") + " 天"),
                        fact("入职状态", "待新人填写，尚未创建账号"));
        return new Reply(
                List.of(
                        status("已完成：生成入职链接", "success"),
                        block("facts", "入职邀请", Map.of("items", facts)),
                        text("请将链接单独发给新人，由本人填写并提交入职资料。"),
                        buttons(actions)),
                actions,
                null);
    }

    private static Long longValue(Map<String, Object> m, String k) {
        return m.get(k) instanceof Number n ? n.longValue() : null;
    }

    private static String value(
            Map<String, String> a, String k, Map<String, Object> old, String original) {
        return a.getOrDefault(k, Objects.toString(old.get(original), null));
    }
}
