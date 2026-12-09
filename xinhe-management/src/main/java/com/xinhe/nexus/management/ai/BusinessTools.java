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

    BusinessTools(CrmService crm, ManagementSystemService sys) {
        this.crm = crm;
        this.sys = sys;
        this.lookup = new TargetLookup(crm, sys);
        add("system_help", "查阅芯河操作手册中的操作步骤", "", false, "topic", "");
        add("plan_list", "查询本人的每日或每周计划待办", "crm:plan:view", false, "period day completed page", "");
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
        add("user_list", "查询当前公司用户", "system:user:view", false, "keyword page", "");
        add(
                "user_create",
                "新建普通员工账号",
                "system:user:create",
                true,
                "name phone position email",
                "name phone position");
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
        return u.companyId() != null
                && !u.mustChangePassword()
                && (u.roles().contains("COMPANY_ADMIN")
                        || u.permissions().contains("*")
                        || u.permissions().contains(s.permission()));
    }

    Spec spec(ManagementUser u, String name) {
        Spec s = specs.get(name);
        if (s == null || !allowed(u, s))
            throw new ManagementException(HttpStatus.FORBIDDEN, "无权执行该业务操作");
        return s;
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
                                                            LABELS.get(k));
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
                    List.of(option("VISIT", "拜访"), option("ONLINE", "线上"), option("OTHER", "其他"));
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
                                    "在「系统管理 → 用户管理」新建用户。填写姓名和手机号，选择普通员工身份及岗位，核对所属公司后保存。",
                                    "系统管理 §3.5",
                                    "打开用户管理",
                                    "user.list",
                                    "user_list"));

    private Reply help(ManagementUser user, String topic) {
        var guide = GUIDES.getOrDefault(Objects.toString(topic, ""), null);
        if (guide == null) return Reply.say("你想了解每日计划、每周计划、客户、跟进记录，还是员工账号的操作？");
        var blocks = new ArrayList<Map<String, Object>>();
        blocks.add(text(guide.steps()));
        blocks.add(text("操作手册 · " + guide.source()));
        if (!allowed(user, specs.get(guide.permission())))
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
        if (spec(u, name).required().contains("id")
                && (raw.getOrDefault("id", "").isBlank() || "all".equals(raw.get("targetMode"))))
            return lookup(u, name, raw);
        return prepare(u, name, TargetLookup.businessArgs(raw), false);
    }

    Reply repeatPreview(ManagementUser u, Draft d) {
        if (d.selection() == null) return prepare(u, d.tool(), d.args());
        if (d.selection().selected().isEmpty()) return picker(u, d);
        return select(u, d, d.selection().selected(), Map.of());
    }

    Reply resume(ManagementUser u, Draft d) {
        if (d.selection() == null) return prepare(u, d.tool(), d.args());
        return refreshTargets(u, d);
    }

    private List<Candidate> visibleCandidates(
            ManagementUser user, String tool, Map<String, String> scope) {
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
                        && spec(u, tool).write()) return select(u, d, allowed, Map.of());
        return picker(u, d);
    }

    private Reply picker(ManagementUser u, Draft d) {
        return TargetLookup.picker(d, spec(u, d.tool()).title(), spec(u, d.tool()).write());
    }

    Reply selectionText(ManagementUser u, Draft d, String text) {
        var result = TargetLookup.match(d, text);
        if (result == null) return null;
        if (text.matches(".*(删|勾|完成|修改).*") && !Objects.equals(TurnIntent.tool(text, d), d.tool()))
            return null;
        if (d.selection().candidates().isEmpty()) return lookup(u, d.tool(), d.args());
        if ((result.size() > 1 && !spec(u, d.tool()).write())
                || result.isEmpty() && d.selection().selected().isEmpty()) {
            var current = visibleCandidates(u, d.tool(), d.args());
            if (!current.equals(d.selection().candidates())) return refreshTargets(u, d);
            return picker(u, d);
        }
        if (result.isEmpty()) return select(u, d, d.selection().selected(), Map.of());
        return select(u, d, result, Map.of());
    }

    Reply select(ManagementUser u, Draft d, List<String> ids, Map<String, String> updated) {
        var spec = spec(u, d.tool());
        if (ids.isEmpty() || (!spec.write() && ids.size() != 1))
            throw new IllegalArgumentException("请选择要办理的记录");
        var chosen =
                d.selection().candidates().stream()
                        .filter(c -> ids.contains(c.id()) && c.blocked() == null)
                        .toList();
        if (chosen.size() != ids.size() || new HashSet<>(ids).size() != ids.size())
            throw new IllegalArgumentException("所选记录已变化，请重新查询");
        var currentCandidates = new HashSet<>(visibleCandidates(u, d.tool(), d.args()));
        if (!currentCandidates.containsAll(chosen)) return refreshTargets(u, d);
        var args = new LinkedHashMap<>(d.args());
        args.putAll(TargetLookup.businessArgs(updated));
        var single = TargetLookup.businessArgs(args);
        single.put("id", chosen.getFirst().id());
        var reply = prepare(u, d.tool(), single, false);

        if (!spec.write()) return reply;
        boolean ready =
                reply.actions().stream().anyMatch(action -> "confirm".equals(action.get("id")));
        if (reply.draft() == null) return reply;
        if (ready && !Objects.equals(reply.draft().version(), chosen.getFirst().version()))
            return refreshTargets(u, d);
        args.putAll(reply.draft().args());
        args.remove("id");
        var selectedDraft =
                new Draft(
                        d.tool(),
                        args,
                        null,
                        d.day(),
                        new Selection(d.selection().candidates(), List.copyOf(ids), ready));
        var excluded =
                d.selection().candidates().stream()
                        .filter(c -> c.blocked() != null)
                        .map(c -> c.label() + "（" + c.blocked() + "）")
                        .toList();
        if (chosen.size() == 1) {
            var blocks = new ArrayList<>(reply.blocks());
            blocks.addFirst(text("已选 1 条：" + chosen.getFirst().label()));
            if (!excluded.isEmpty()) blocks.add(1, text("已排除：" + String.join("、", excluded)));
            return new Reply(blocks, reply.actions(), selectedDraft);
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
                        var shared = new LinkedHashMap<>(item);
                        shared.remove("previous");
                        facts.add(shared);
                    }
            }
        }
        blocks.add(block("facts", "操作摘要", Map.of("items", facts)));
        blocks.add(TargetLookup.list(chosen));
        for (var block : reply.blocks())
            if (Set.of("form", "actions").contains(block.get("type"))) blocks.add(block);
        if (!excluded.isEmpty()) blocks.add(1, text("已排除：" + String.join("、", excluded)));
        return new Reply(blocks, reply.actions(), selectedDraft);
    }

    private Reply refreshTargets(ManagementUser u, Draft d) {
        var args = new LinkedHashMap<>(d.args());
        args.remove("targetMode");
        spec(u, d.tool());

        var items = visibleCandidates(u, d.tool(), args);
        var fresh =
                picker(
                        u,
                        new Draft(
                                d.tool(),
                                args,
                                null,
                                LocalDate.now(clock).toString(),
                                new Selection(items, List.of(), false)));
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
        for (String k : s.keys()) {
            boolean required = s.required().contains(k);
            String v = a.get(k);
            if ("id".equals(k) && v != null) continue;
            if (v == null && !required) {
                if ((name.endsWith("_create") || name.equals("follow_add")) && !k.equals("day"))
                    summary.add(
                            fact(
                                    LABELS.get(k),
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
                        summary.add(fact(LABELS.get(k), matches.getFirst().get("label")));
                        continue;
                    }
                    if (!matches.isEmpty()) opts = matches;
                }
                if (!k.equals("assignee")) a.remove(k);
                if (opts.isEmpty()) throw new IllegalArgumentException("当前没有可选的" + LABELS.get(k));
                fields.add(
                        Map.of(
                                "key",
                                k,
                                "label",
                                LABELS.get(k),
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
                                LABELS.get(k),
                                "required",
                                true));
            else
                summary.add(
                        fact(
                                LABELS.get(k),
                                switch (k) {
                                    case "period" -> v.equals("weekly") ? "每周" : "每日";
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
        if (name.equals("user_create") || name.equals("user_delete"))
            summary.add(fact("目标公司", u.companyName()));
        if (name.equals("user_create")) summary.add(fact("账号类型", "普通员工"));
        if (name.equals("plan_create") && !a.containsKey("day"))
            summary.add(fact("业务日期", start(period(a), day)));
        if (name.equals("user_delete")) summary.add(fact("影响", "解除该员工与本公司的关系并移除本公司权限"));
        if (name.equals("plan_delete")) summary.add(fact("影响", "该计划项将从计划列表中移除"));
        var blocks = new ArrayList<Map<String, Object>>();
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
        if (!summary.isEmpty()) blocks.add(block("facts", "操作摘要", Map.of("items", summary)));
        List<Map<String, Object>> actions;
        if (fields.isEmpty()) {
            actions =
                    List.of(
                            action(
                                    "confirm",
                                    "确认提交",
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
                            default -> new String[] {"id", "occurredAt", "content"};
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
                        "period",
                        a.getOrDefault("period", "")));
        if ((long) page * size < total) {
            var next = new LinkedHashMap<>(a);
            next.put("page", Integer.toString(page + 1));
            var acts = List.of(action("more", "下一页", "secondary", List.of()));
            navigation.addAll(acts);
            return new Reply(
                    List.of(table, buttons(acts)),
                    navigation,
                    new Draft(s.name(), next, null, null));
        }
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
            return new Reply(List.of(table, buttons(suggestions)), suggestions, null);
        }
        return new Reply(List.of(table), navigation, null);
    }

    Reply useCurrentDate(ManagementUser u, Draft draft) {
        var args = new LinkedHashMap<>(draft.args());
        args.put("day", start(period(args), LocalDate.now(clock)).toString());
        return draft.selection() == null
                ? prepare(u, draft.tool(), args)
                : select(u, draft, draft.selection().selected(), Map.of("day", args.get("day")));
    }

    Reply commit(ManagementUser u, Draft d) {
        Spec s = spec(u, d.tool());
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
            Reply receipt = null;
            for (var c : selected.stream().sorted(Comparator.comparing(Candidate::id)).toList()) {
                var params = TargetLookup.businessArgs(d.args());
                params.put("id", c.id());
                var result = commit(u, new Draft(d.tool(), params, c.version(), d.day()));
                receipt = result;
                if (result.draft() != null)
                    throw new ManagementException(HttpStatus.CONFLICT, "记录已变化，整批未提交，请重新查询");
            }
            if (selected.size() == 1) return receipt;
            return new Reply(
                    List.of(
                            status("已完成：" + s.title() + "，共 " + selected.size() + " 条", "success"),
                            TargetLookup.list(selected)),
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
            case "user_create" ->
                    id =
                            ((Number)
                                            sys.createUser(
                                                            u,
                                                            new UserCreate(
                                                                    u.companyId(),
                                                                    null,
                                                                    a.get("name"),
                                                                    a.get("phone"),
                                                                    a.get("email"),
                                                                    false,
                                                                    number(a.get("position"))))
                                                    .get("id"))
                                    .longValue();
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
        if (a.containsKey("name")) details.add(fact("名称", a.get("name")));
        var blocks =
                new ArrayList<>(
                        List.of(
                                status("已完成：" + s.title(), "success"),
                                block("facts", "业务回执", Map.of("items", details))));
        if (s.name().startsWith("plan_") && !s.name().endsWith("delete")) {
            List<Map<String, Object>> acts =
                    List.of(
                            Map.of(
                                    "id",
                                    "view",
                                    "kind",
                                    "navigate",
                                    "routeKey",
                                    period(a) == PlanPeriod.DAILY
                                            ? "dailyPlan.item"
                                            : "weeklyPlan.item",
                                    "params",
                                    Map.of("id", String.valueOf(id)),
                                    "label",
                                    "查看详情"));
            blocks.add(buttons(acts));
            return new Reply(blocks, acts, null);
        }
        return new Reply(blocks, List.of(), null);
    }

    private static Long longValue(Map<String, Object> m, String k) {
        return m.get(k) instanceof Number n ? n.longValue() : null;
    }

    private static String value(
            Map<String, String> a, String k, Map<String, Object> old, String original) {
        return a.getOrDefault(k, Objects.toString(old.get(original), null));
    }
}
