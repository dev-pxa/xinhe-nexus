package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;
import static com.xinhe.nexus.management.ai.Cards.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.CrmService;
import com.xinhe.nexus.management.service.CrmService.*;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

final class FollowActions extends BatchCards {
    static final String SCHEDULE = "follow_schedule",
            CORRECT = "follow_correct",
            INACTIVE = "customer_inactive";
    static final List<Option> FIELDS =
            List.of(
                    opt("content", "沟通内容"),
                    opt("feedback", "客户反馈"),
                    opt("amount", "报价金额"),
                    opt("next", "下一步行动"),
                    opt("when", "下次回访"),
                    opt("commitment", "双方承诺"));

    FollowActions(CrmService crm, Clock clock) {
        super(crm, clock);
    }

    Reply inactive(ManagementUser u, Map<String, String> a, String cmd, AiInputs.Forms forms) {
        if (cmd.equals("visits")) {
            check(can(u, "plan:view") && can(u, "plan:create"), "无权安排回访");
            return schedule(
                    u,
                    new LinkedHashMap<>(Map.of("_bound", a.get("_shown"), "_choose", "true")),
                    "open",
                    EMPTY);
        }
        if (cmd.equals("adjust")) {
            var c = new Cards("调整筛选", Icon.filter, "本人负责");
            c.form(
                    "settings",
                    List.of(
                            Field.input("days", "至少多少天未联系", "number"),
                            Field.select(
                                    "range",
                                    "客户范围",
                                    List.of(opt("mine", "全部符合条件的客户"), opt("never", "仅从未跟进的客户")),
                                    "rows")),
                    Map.of(
                            "days",
                            a.getOrDefault("days", "30"),
                            "range",
                            "never".equals(a.get("range")) ? "never" : "mine"));
            c.step("apply", "settings");
            return c.build(draft(INACTIVE, a));
        }
        if (cmd.equals("apply") || cmd.equals("filter")) a.remove("page");
        a.putAll(forms.form("settings"));
        a.putAll(forms.form("filters"));
        var raw = a.getOrDefault("days", "never".equals(a.get("range")) ? "0" : "30");
        check(raw.matches("[0-9]{1,4}"), "请填写 0 至 3650 的整数天数");
        int days = Integer.parseInt(raw);
        check(days <= 3650, "筛选日期范围过大");
        var cutoff = today().minusDays(days);
        var rows =
                crm.inactiveCustomers(u, cutoff).stream()
                        .filter(
                                r ->
                                        r.get("lastContact") == null
                                                || !"never".equals(a.get("range")))
                        .toList();
        var c = new Cards("待联系客户", Icon.follow, "本人负责 " + rows.size() + " 家");
        var periods =
                new ArrayList<>(
                        List.of(
                                opt("7", "7 天"),
                                opt("15", "15 天"),
                                opt("30", "30 天"),
                                opt("60", "60 天")));
        if (periods.stream().noneMatch(p -> p.value().equals(raw)))
            periods.add(opt(raw, raw + " 天"));
        c.filters(
                List.of(Field.select("days", "未联系天数", periods, "segmented")), Map.of("days", raw));
        c.info(("never".equals(a.get("range")) ? "仅从未跟进 · " : "联系或建档日期截至 ") + cutoff, Icon.clock);
        var page = slice(a, rows, 5);
        var items = new ArrayList<Item>();
        for (var r : page) {
            boolean never = r.get("lastContact") == null;
            LocalDate dt = date(str(r, never ? "opened" : "lastContact"));
            items.add(
                    new Item(
                            str(r, "customerName"),
                            (never ? "建档于 " : "上次联系 ") + dt.format(DAY),
                            List.of(),
                            List.of(
                                    new Tag(
                                            never
                                                    ? "从未跟进"
                                                    : java.time.temporal.ChronoUnit.DAYS.between(
                                                                    dt, today())
                                                            + " 天",
                                            never ? "neutral" : "warning"))));
        }
        c.list(items, "list", "没有符合条件的客户");
        pages(c, a, rows.size(), 5);
        a.put("_shown", join(page.stream().map(CardSupport::key).toList()));
        a.put("_matches", join(rows.stream().map(CardSupport::key).toList()));
        var filter = c.change("adjust", "调整筛选");
        if (!page.isEmpty() && can(u, "plan:create") && can(u, "plan:view"))
            c.buttons(c.next("visits", "安排回访"), filter);
        else c.buttons(filter);
        return c.build(draft(INACTIVE, a));
    }

    Reply correct(ManagementUser u, Map<String, String> a, String cmd, AiInputs.Forms forms) {
        check(can(u, "followup:view"), "没有查看跟进记录的权限");
        var customers = new CustomerChanges(crm, clock).find(u, a, false);
        var picker = select(CORRECT, a, customers, cmd, forms, "选择要更正的客户", Icon.customer, true);
        if (picker != null) return picker;
        var customer = take(customers, selected(a)).getFirst();
        long id = Long.parseLong(customer.id());
        var records =
                crm.followups(u, id).stream()
                        .filter(
                                r ->
                                        mine(u, r.get("createdBy"))
                                                && (!a.containsKey("sourceDay")
                                                        || str(r, "occurredAt")
                                                                .startsWith(a.get("sourceDay"))))
                        .toList();
        if (records.isEmpty()) return Reply.say("没找到你登记的这条跟进，请核对客户和沟通日期。");
        if (cmd.equals("contact")) a.put("_contact", forms.form("contact").get("ref"));
        if (!a.containsKey("_contact") && records.size() > 1) {
            var c = new Cards("选择原跟进", Icon.follow, customer.name());
            var opts =
                    records.stream()
                            .map(
                                    r ->
                                            opt(
                                                    key(r),
                                                    str(r, "occurredAt").replace("T", " ")
                                                            + " · "
                                                            + str(r, "content")))
                            .toList();
            c.form("contact", List.of(Field.select("ref", "沟通记录", opts, "rows")), Map.of());
            c.step("contact", "contact");
            return step(c, CORRECT, a, "contact");
        }
        a.putIfAbsent("_contact", key(records.getFirst()));
        var row =
                records.stream()
                        .filter(r -> key(r).equals(a.get("_contact")))
                        .findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("跟进已更新，请重新核对"));
        if (cmd.equals("settings")) a.putAll(forms.form("settings"));
        var field = a.getOrDefault("field", "");
        var next = a.getOrDefault("replacement", "").strip();
        if (field.isBlank()
                || next.isBlank()
                || FIELDS.stream().noneMatch(o -> o.value().equals(field))) {
            var c = new Cards("更正跟进记录", Icon.edit, customer.name());
            c.paragraph(str(row, "content"));
            c.form(
                    "settings",
                    List.of(
                            Field.select("field", "更正字段", FIELDS, "dropdown"),
                            Field.input("replacement", "更正后的内容", "textarea")),
                    Map.of("field", field, "replacement", next));
            c.step("settings", "settings");
            return step(c, CORRECT, a, "settings");
        }
        String key =
                switch (field) {
                    case "amount" -> "quoteAmount";
                    case "when" -> "nextActionAt";
                    case "next" -> "nextAction";
                    case "feedback" -> "customerFeedback";
                    default -> field;
                };
        if (field.equals("when")) next = time(next).toString();
        if (field.equals("amount")) {
            check(next.matches("[0-9]{1,16}(\\.[0-9]{1,2})?"), "报价金额应为非负数字，最多两位小数");
            next = new BigDecimal(next).toPlainString();
        }
        var c = new Cards("核对跟进更正", Icon.edit, customer.name());
        String before = Objects.toString(row.get(key), "未填写").replaceFirst("(?<=\\d)T(?=\\d)", " ");
        String after = next.replaceFirst("(?<=\\d)T(?=\\d)", " ");
        c.info("原记录和附件都会保留。", Icon.clock);
        c.facts(
                List.of(
                        fact("沟通时间", str(row, "occurredAt").replace('T', ' ')),
                        fact("原始内容", str(row, "content")),
                        Map.of("label", label(FIELDS, field), "value", after, "previous", before)));
        if (!cmd.equals("confirm")) {
            a.put("replacement", next);
            c.confirm();
            return step(c, CORRECT, a, "preview");
        }
        crm.correctFollowup(u, id, Long.parseLong(key(row)), field, next);
        var receipt = new Cards("跟进更正", Icon.follow, customer.name());
        if (field.equals("when")
                && can(u, "plan:view")
                && can(u, "plan:create")
                && can(u, "plan:edit")
                && mine(u, crm.customer(u, id).get("ownerUserId"))) {
            var linked =
                    crm.scheduledVisits(u, id, false).stream()
                            .filter(r -> str(r, "contactId").equals(str(row, "originalId")))
                            .toList();
            if (!linked.isEmpty()) {
                receipt.success("跟进已更正，关联计划尚未调整");
                receipt.buttons(receipt.next("sync", "核对关联计划"), receipt.change("cancel", "暂不调整"));
                var follow = new LinkedHashMap<String, String>();
                follow.put("_bound", "" + id);
                follow.put("_root", str(row, "originalId"));
                follow.put("_customerName", customer.name());
                follow.put("nextActionAt", next);
                return step(receipt, SCHEDULE, follow, "sync");
            }
        }
        var view = receipt.detail("customer.detail", "" + id);
        boolean canSchedule =
                Workflows.allowed(u, SCHEDULE) && mine(u, crm.customer(u, id).get("ownerUserId"));
        if (canSchedule) receipt.buttons(receipt.next("schedule", "安排回访"), view);
        else receipt.buttons(view);
        var saved = receipt.receipt("跟进已更正，原记录已保留");
        return canSchedule
                ? new Reply(
                        saved.blocks(),
                        saved.actions(),
                        afterSave(
                                "" + id,
                                customer.name(),
                                number(row.get("originalId")),
                                today(),
                                null))
                : saved;
    }

    static Draft afterSave(
            String customerId, String name, long contact, LocalDate day, String when) {
        var next = new LinkedHashMap<String, String>();
        next.put("_bound", customerId);
        next.put("_root", Long.toString(contact));
        next.put("_customerName", name);
        next.put("_step", "saved");
        if (when != null
                && when.length() >= 16
                && when.substring(0, 10).compareTo(day.toString()) > 0)
            next.put("nextActionAt", when);
        return new Draft(SCHEDULE, next, null, day.toString());
    }

    Reply schedule(ManagementUser u, Map<String, String> a, String cmd, AiInputs.Forms forms) {
        check(
                can(u, "plan:create")
                        && can(u, "plan:view")
                        && can(u, "customer:view")
                        && can(u, "followup:view"),
                "没有关联回访计划的权限");
        var rows = new CustomerChanges(crm, clock).find(u, a, true);
        if (a.containsKey("_root"))
            check(
                    rows.size() == 1 && rows.getFirst().id().equals(a.get("_bound")),
                    "来源客户已变化，请重新核对");
        if (cmd.equals("batchNext")) nextBatch(a, rows);
        var picker = select(SCHEDULE, a, rows, cmd, forms, "选择回访客户", Icon.follow, false);
        if (picker != null) return picker;
        var chosen = take(rows, selected(a));
        if (cmd.equals("settings")) a.put("nextActionAt", forms.form("settings").get("when"));
        if (!a.containsKey("nextActionAt") || a.get("nextActionAt").length() < 16) {
            var c = new Cards("安排回访", Icon.schedule, chosen.size() + " 家客户");
            c.list(chosen.stream().map(r -> new Item(r.name(), "")).toList(), "compact", "暂无客户");
            c.form("settings", List.of(Field.input("when", "回访时间", "datetime")), Map.of());
            c.step("settings", "settings");
            return step(c, SCHEDULE, a, "settings");
        }
        var when = time(a.get("nextActionAt"));
        check(when.isAfter(LocalDateTime.now(clock)), "请选择未来的回访时间");
        if (cmd.equals("resolveVisit")) a.putAll(forms.form("duplicates"));
        boolean commit = cmd.equals("confirm");
        if (commit)
            for (var row : chosen.stream().sorted(Comparator.comparing(Candidate::id)).toList())
                crm.lockCustomerVersion(u, Long.parseLong(row.id()), row.version());
        var fields = new ArrayList<Field>();
        var roots = new HashMap<String, Long>();
        var c = new Cards("核对回访计划", Icon.schedule, chosen.size() + " 家客户");
        if (a.containsKey("_root")) c.info("跟进已保存，本次只处理回访计划。", Icon.follow);
        exclusions(c, a, rows);
        var summary = new ArrayList<List<String>>();
        for (var row : chosen) {
            long id = Long.parseLong(row.id());
            var contacts = crm.followups(u, id);
            var contact =
                    contacts.stream()
                            .filter(
                                    r ->
                                            !a.containsKey("_root")
                                                    || str(r, "originalId").equals(a.get("_root")))
                            .findFirst();
            if (a.containsKey("_root")) check(contact.isPresent(), "原跟进已变化，请重新核对");
            String expected = contact.map(CardSupport::key).orElse("");
            Long root = contact.map(r -> ref(r, "originalId")).orElse(null);
            roots.put(row.id(), root);
            var visits =
                    crm.scheduledVisits(u, id, commit).stream()
                            .filter(
                                    r ->
                                            (root != null && root.equals(ref(r, "contactId")))
                                                    || time(str(r, "scheduled"))
                                                            .toLocalDate()
                                                            .equals(when.toLocalDate()))
                            .toList();
            String stamp =
                    expected
                            + "|"
                            + visits.stream().map(r -> key(r) + ":" + str(r, "version")).toList();
            String previous = a.putIfAbsent("_visits" + id, stamp);
            check(previous == null || previous.equals(stamp), "跟进或已有安排已变化，请重新核对");
            String target = a.get("visit" + id);
            if (!visits.isEmpty() && target == null) {
                if (commit) throw new IllegalArgumentException("请先核对重复安排");
                var choices = new ArrayList<Option>();
                for (var visit : visits) {
                    c.info(
                            row.name() + " 已有回访：" + time(str(visit, "scheduled")).format(AT),
                            Icon.clock);
                    c.buttons(c.detail("dailyPlan.item", key(visit)));
                    if (can(u, "plan:edit"))
                        choices.add(
                                opt(
                                        key(visit),
                                        "调整 " + time(str(visit, "scheduled")).format(AT) + " 的计划"));
                }
                choices.add(opt("new", "仍要另建一条"));
                fields.add(Field.select("visit" + id, row.name(), choices, "rows"));
            }
            if (target != null && !target.equals("new"))
                check(visits.stream().anyMatch(v -> key(v).equals(target)), "关联计划已变化");
            summary.add(
                    List.of(
                            row.name(),
                            when.format(AT),
                            target == null || target.equals("new") ? "新增" : "调整原计划"));
        }
        if (!fields.isEmpty()) {
            c.form("duplicates", fields, Map.of());
            c.step("resolveVisit", "duplicates");
            return step(c, SCHEDULE, a, "duplicates");
        }
        if (!commit) {
            if (chosen.size() == 1) {
                var row = chosen.getFirst();
                String visit = a.getOrDefault("visit" + row.id(), "new");
                boolean create = visit.equals("new");
                Map<String, Object> original =
                        create
                                ? Map.of()
                                : crm.planItem(PlanPeriod.DAILY, u, Long.parseLong(visit));
                c.facts(
                        List.of(
                                fact("办理方式", summary.getFirst().getLast()),
                                fact("计划名称", create ? "回访" + row.name() : str(original, "name")),
                                fact("回访时间", when.format(AT)),
                                fact("关联客户", row.name()),
                                fact("计划级别", PlanChanges.priority(str(original, "priority"))),
                                fact(
                                        "协助人",
                                        str(original, "collaboratorName").isBlank()
                                                ? "未填写"
                                                : str(original, "collaboratorName")),
                                fact(
                                        "备注",
                                        str(original, "remark").isBlank()
                                                ? "未填写"
                                                : str(original, "remark"))));
            } else table(c, List.of("客户名称", "回访时间", "操作"), summary);
            c.confirm();
            return step(c, SCHEDULE, a, "preview");
        }
        var receipt = new Cards("回访安排", Icon.follow, when.format(AT));
        var items = new ArrayList<Item>();
        for (var row : chosen) {
            long id = Long.parseLong(row.id());
            String target = a.getOrDefault("visit" + id, "new");
            long planId;
            if (target.equals("new")) {
                var result =
                        crm.addPlanItem(
                                PlanPeriod.DAILY,
                                u,
                                new DailyPlanItemInput(
                                        "回访" + row.name(),
                                        null,
                                        "联系时间 " + when.toLocalTime(),
                                        id,
                                        null,
                                        null,
                                        null,
                                        null,
                                        false,
                                        when.toLocalDate()));
                planId = number(result.get("id"));
                crm.linkVisit(u, id, roots.get(row.id()), planId, when);
            } else {
                planId = Long.parseLong(target);
                var r = crm.planItem(PlanPeriod.DAILY, u, planId);
                crm.updatePlanItem(
                        PlanPeriod.DAILY,
                        u,
                        planId,
                        new DailyPlanItemInput(
                                str(r, "name"),
                                (String) r.get("priority"),
                                str(r, "contentHtml")
                                        .replaceFirst(
                                                "联系时间 [0-9]{2}:[0-9]{2}",
                                                "联系时间 " + when.toLocalTime()),
                                id,
                                ref(r, "collaboratorUserId"),
                                (String) r.get("remark"),
                                version(r),
                                ref(r, "assigneeUserId"),
                                null,
                                when.toLocalDate()));
                crm.moveVisit(u, id, planId, when);
            }
            items.add(
                    new Item(
                            row.name(),
                            when.format(AT),
                            receipt.detail("dailyPlan.item", "" + planId)));
        }
        receipt.list(items, "list", "没有待回访的客户");
        return done(receipt, SCHEDULE, a, "已安排 " + items.size() + " 项回访");
    }
}
