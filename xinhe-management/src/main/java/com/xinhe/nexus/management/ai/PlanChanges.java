package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;
import static com.xinhe.nexus.management.ai.Cards.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.CrmService;
import com.xinhe.nexus.management.service.CrmService.*;

import java.time.*;
import java.util.*;

final class PlanChanges extends BatchCards {
    static final List<Option> PRIORITIES =
            List.of(
                    opt("CRITICAL", "重要又紧急"),
                    opt("IMPORTANT", "重要不紧急"),
                    opt("URGENT", "紧急不重要"),
                    opt("ROUTINE", "不重要不紧急"));
    static final String TOOL = "plan_adjust";

    PlanChanges(CrmService crm, Clock clock) {
        super(crm, clock);
    }

    static String priority(String raw) {
        return PRIORITIES.stream()
                .filter(o -> o.value().equals(raw))
                .map(Option::label)
                .findFirst()
                .orElse("未填写");
    }

    Reply render(ManagementUser u, Map<String, String> a, String cmd, AiInputs.Forms forms) {
        if (cmd.equals("mode")) a.put("mode", forms.form("mode").get("mode"));
        String mode = a.getOrDefault("mode", "choose");
        boolean copy = mode.equals("copy"),
                finish = mode.equals("finish"),
                completion = finish || mode.equals("undo"),
                priority = mode.equals("priority");
        boolean weekly = "weekly".equals(a.get("period"));
        if (weekly && !completion) return Reply.say("周计划目前仅支持本周内更新完成状态，不能跨周改期或复制。");
        if (!Set.of("copy", "move", "finish", "undo", "priority", "choose").contains(mode))
            return Reply.say("要复制、改期、修改级别还是更新完成状态？");
        if (copy) check(can(u, "plan:create"), "无权新建计划");
        var period = weekly ? PlanPeriod.WEEKLY : PlanPeriod.DAILY;
        LocalDate source = date(a.getOrDefault("sourceDay", today().toString()));
        if (weekly && !source.with(DayOfWeek.MONDAY).equals(today().with(DayOfWeek.MONDAY)))
            return Reply.say("周计划仅支持更新本周的完成状态。");
        var rows = new ArrayList<Candidate>();
        var data = new LinkedHashMap<String, Map<String, Object>>();
        var bound = split(a.get("_bound"));
        var names = priority ? split(a.get("keyword")) : List.<String>of();
        boolean namedBatch = names.size() > 1;
        for (var r : new PlanCards(crm, clock).plansFor(u, source, weekly, true)) {
            if (!bound.isEmpty() && !bound.contains(key(r))) continue;
            if (truth(a, "_customerOnly") && !TargetLookup.customerRelated(r)) continue;
            if (!str(r, "customerName").contains(a.getOrDefault("customer", ""))) continue;
            if (namedBatch
                    ? !names.contains(str(r, "name"))
                    : !str(r, "name").contains(a.getOrDefault("keyword", ""))) continue;
            if (a.containsKey("completed") && yes(r.get("completed")) != truth(a, "completed"))
                continue;
            String blocked = null;
            if (completion) {
                if (yes(r.get("completed")) == finish) blocked = "无需更改";
                else if (!yes(r.get("canComplete"))) blocked = "无权更改状态";
            } else if (!copy && !mode.equals("choose") && !yes(r.get("canEdit")))
                blocked = "无权修改或已归档";
            String name = str(r, "name");
            String display =
                    name
                            + (str(r, "sourceDate").equals(str(r, "displayDate"))
                                    ? ""
                                    : " · 转自 " + str(r, "sourceDate"));
            if (!str(r, "customerName").isBlank()) display += " · " + str(r, "customerName");
            rows.add(new Candidate(key(r), name, display, version(r), blocked));
            data.put(key(r), r);
        }
        if (namedBatch && cmd.equals("open")) {
            var missing =
                    names.stream()
                            .filter(n -> rows.stream().noneMatch(r -> r.name().equals(n)))
                            .toList();
            if (!missing.isEmpty())
                return Reply.say(
                        source + " 的计划里没找到「" + String.join("」「", missing) + "」。本次没有修改，请核对日期和计划名称。");
            if (rows.size() == names.size()) a.put("range", "all");
            else a.remove("range");
        }
        if (cmd.equals("batchNext")) nextBatch(a, rows);
        if (cmd.equals("mode")) a.remove("_snapshot");
        Reply picker = select(TOOL, a, rows, cmd, forms, "选择计划", Icon.plan, false);
        if (picker != null && picker.draft() != null && truth(a, "_customerOnly")) {
            var blocks = new ArrayList<Map<String, Object>>();
            blocks.add(text("今天未完成的计划中，以下候选关联了客户或含有回访、报价等线索。请勾选要移到明天的计划，其他计划保持不变。"));
            blocks.addAll(picker.blocks());
            return new Reply(blocks, picker.actions(), picker.draft());
        }
        if (picker != null) return picker;
        var chosen = take(rows, selected(a));
        if (mode.equals("move")) for (var row : chosen) a.put("_name" + row.id(), row.name());
        if (mode.equals("choose")) {
            var c = new Cards("怎么安排这条计划？", Icon.schedule, "");
            c.list(
                    chosen.stream()
                            .map(r -> new Item(r.label(), str(data.get(r.id()), "sourceDate")))
                            .toList(),
                    "compact",
                    "暂无计划");
            c.form(
                    "mode",
                    List.of(
                            Field.select(
                                    "mode",
                                    "办理方式",
                                    List.of(opt("copy", "保留原计划，再建一条"), opt("move", "只修改原计划的日期")),
                                    "rows")),
                    Map.of());
            c.step("mode", "mode");
            return step(c, TOOL, a, "mode");
        }
        if (cmd.equals("settings")) {
            var values = forms.form("settings");
            if (priority) a.put("priority", values.get("priority"));
            else
                for (var row : chosen) {
                    String field = "d" + row.id(), v = values.get(field);
                    if ("other".equals(v)) v = forms.form(field).get("date");
                    a.put(field, date(v).toString());
                }
        }
        if (cmd.equals("confirm")) check(stage(a).equals("preview"), "请重新核对计划");
        if (!completion
                && !cmd.equals("confirm")
                && !cmd.equals("settings")
                && !cmd.equals("review")
                && !(cmd.equals("resume") && stage(a).equals("preview"))) {
            var c =
                    new Cards(
                            priority ? "调整计划级别" : copy ? "复制每日计划" : "调整计划日期",
                            Icon.schedule,
                            "已选 " + chosen.size() + " 项");
            var fields = new ArrayList<Field>();
            var values = new LinkedHashMap<String, String>();
            if (priority) {
                fields.add(Field.select("priority", "计划级别", PRIORITIES, "rows"));
                for (var p : PRIORITIES)
                    if (p.value().equals(a.get("priority")) || p.label().equals(a.get("priority")))
                        values.put("priority", p.value());
                c.list(
                        chosen.stream()
                                .map(
                                        r ->
                                                new Item(
                                                        r.label(),
                                                        priority(
                                                                str(data.get(r.id()), "priority"))))
                                .toList(),
                        "compact",
                        "暂无计划");
            } else {
                c.facts(List.of(fact("查询日期", source)));
                for (var row : chosen) {
                    String k = "d" + row.id();
                    var selectedDay = a.getOrDefault(k, a.get("day"));
                    var days = new ArrayList<Option>();
                    for (int i = 0; i < 7; i++) {
                        var day = today().plusDays(i);
                        days.add(
                                opt(
                                        day.toString(),
                                        day.format(DAY)
                                                + " · 周"
                                                + "一二三四五六日"
                                                        .charAt(
                                                                day.getDayOfWeek().getValue()
                                                                        - 1)));
                    }
                    if (selectedDay != null) {
                        var chosenDay = date(selectedDay);
                        if (!chosenDay.isBefore(today())) {
                            if (chosenDay.isAfter(today().plusDays(6)))
                                days.add(opt(selectedDay, selectedDay));
                            values.put(k, selectedDay);
                        }
                    }
                    days.add(opt("other", "其他日期"));
                    fields.add(Field.select(k, row.label(), days, "dropdown"));
                }
            }
            c.form("settings", fields, values);
            var refs = new ArrayList<>(List.of("settings"));
            if (!priority)
                for (var row : chosen) {
                    var k = "d" + row.id();
                    c.form(
                            k,
                            List.of(Field.input("date", row.name() + " · 自选日期", "date")),
                            Map.of());
                    c.whenEqual(k, "settings", k, "other");
                    refs.add(k);
                }
            c.buttons(
                    c.next("settings", "核对安排", refs.toArray(String[]::new)),
                    c.change("cancel", "取消"));
            return step(c, TOOL, a, "settings");
        }
        String title = completion ? "更新完成状态" : priority ? "调整级别" : copy ? "复制计划" : "改期";
        var c =
                new Cards(
                        completion ? "核对计划完成状态" : "核对" + title,
                        Icon.schedule,
                        "共 " + chosen.size() + " 项");
        var diff = new ArrayList<List<String>>();
        var details = new TreeMap<String, Map<String, Object>>();
        var info = new ArrayList<Item>();
        var unchanged = new ArrayList<String>();
        for (var row : chosen) {
            var r = crm.planItem(period, u, Long.parseLong(row.id()));
            check(version(r) == row.version(), "计划有变化，请重新核对");
            var old =
                    completion
                            ? (finish ? "未完成" : "已完成")
                            : priority ? priority(str(r, "priority")) : str(r, "sourceDate");
            var value =
                    completion
                            ? (finish ? "已完成" : "未完成")
                            : priority
                                    ? label(PRIORITIES, a.get("priority"))
                                    : a.getOrDefault("d" + row.id(), a.get("day"));
            if (!priority && !completion) check(!date(value).isBefore(today()), "不能安排到过去的日期");
            if (!copy && old.equals(value)) {
                unchanged.add(row.name());
                continue;
            }
            diff.add(List.of(row.name(), old, value));
            details.put(row.id(), r);
            var extra = new ArrayList<String>();
            if (r.get("customerId") != null) {
                if (copy) check(!str(r, "customerName").isBlank(), "原计划含不可见客户，请核对关联权限");
                if (!str(r, "customerName").isBlank()) extra.add("客户 " + str(r, "customerName"));
            }
            if (r.get("assigneeUserId") != null) extra.add("指派给 " + str(r, "ownerName"));
            if (r.get("collaboratorUserId") != null) extra.add("协助 " + str(r, "collaboratorName"));
            if (copy) {
                extra.add("级别 " + priority(str(r, "priority")));
                extra.add("备注 " + Objects.toString(r.get("remark"), "未填写"));
            }
            if (!completion
                    && !priority
                    && str(r, "contentHtml")
                            .matches(
                                    "(?s).*(今天|明天|后天|星期.|周[一二三四五六日]|[0-9]+月|[0-9]{4}-[0-9]{2}-).*"))
                extra.add("正文中有日期，请核对原文");
            if (!extra.isEmpty()) info.add(new Item(row.name(), String.join(" · ", extra)));
        }
        if (diff.isEmpty())
            return done(c, TOOL, a, "本批 " + chosen.size() + " 项计划已符合要求，无需修改。", 0);
        if (!cmd.equals("confirm")) {
            if (copy) c.info("保留原计划，新计划从未完成开始。", Icon.add);
            exclusions(c, a, rows);
            if (!unchanged.isEmpty()) c.notice(String.join("、", unchanged) + " 已符合要求，不会修改。");
            table(
                    c,
                    List.of(
                            "计划名称",
                            completion ? "原状态" : priority ? "原级别" : "原日期",
                            completion ? "新状态" : priority ? "新级别" : "新日期"),
                    diff);
            if (!info.isEmpty()) c.list(info, "list", "关联信息");
            c.confirm();
            return step(c, TOOL, a, "preview");
        }
        for (var e : details.entrySet()) {
            var r = e.getValue();
            long id = Long.parseLong(e.getKey());
            if (completion) crm.completePlanItem(period, u, id, finish, version(r));
            else {
                var input =
                        new DailyPlanItemInput(
                                str(r, "name"),
                                priority ? a.get("priority") : (String) r.get("priority"),
                                (String) r.get("contentHtml"),
                                ref(r, "customerId"),
                                ref(r, "collaboratorUserId"),
                                (String) r.get("remark"),
                                copy ? null : version(r),
                                ref(r, "assigneeUserId"),
                                null,
                                priority
                                        ? null
                                        : date(a.getOrDefault("d" + e.getKey(), a.get("day"))));
                if (copy) {
                    crm.lockCopySource(u, id, version(r));
                    crm.addPlanItem(period, u, input);
                } else crm.updatePlanItem(period, u, id, input);
            }
        }
        var result = new Cards("计划处理结果", Icon.plan, "本批 " + chosen.size() + " 项");
        result.metrics(
                List.of(
                        new Metric(copy ? "已复制" : "已处理", diff.size(), null),
                        new Metric("无需更改", chosen.size() - diff.size(), null),
                        new Metric("待办理", split(a.get("_remaining")).size(), null)));
        result.list(
                diff.stream().map(row -> new Item(row.getFirst(), row.getLast())).toList(),
                "list",
                "暂无计划");
        result.buttons(
                result.route(weekly ? "weeklyPlan.list" : "dailyPlan.list", Map.of(), "查看计划"));
        return done(result, TOOL, a, "已" + title + "，共 " + diff.size() + " 项", diff.size());
    }
}
