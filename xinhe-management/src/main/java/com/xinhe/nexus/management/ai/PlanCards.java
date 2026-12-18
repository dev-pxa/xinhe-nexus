package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;
import static com.xinhe.nexus.management.ai.Cards.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.*;
import com.xinhe.nexus.management.service.CrmService.*;

import java.time.*;
import java.util.*;
import java.util.stream.Collectors;

final class PlanCards extends CardSupport {
    PlanCards(CrmService crm, Clock clock) {
        super(crm, clock);
    }

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> plansFor(
            ManagementUser u, LocalDate day, boolean weekly, boolean own) {
        var period = weekly ? PlanPeriod.WEEKLY : PlanPeriod.DAILY;
        if (weekly) day = day.with(DayOfWeek.MONDAY);
        var result = new ArrayList<Map<String, Object>>();
        for (int p = 1; ; p++) {
            var page =
                    crm.planItems(
                            period,
                            u,
                            day.getYear(),
                            day.getMonthValue(),
                            p,
                            100,
                            own ? u.id() : null,
                            day,
                            null);
            var rows = (List<Map<String, Object>>) page.get("items");
            result.addAll(rows);
            if (rows.isEmpty() || result.size() >= ((Number) page.get("total")).longValue())
                return result;
        }
    }

    static String executor(Map<String, Object> r) {
        return str(r, r.get("assigneeUserId") == null ? "ownerId" : "assigneeUserId");
    }

    Reply plans(
            ManagementUser u,
            String tool,
            Map<String, String> a,
            String cmd,
            AiInputs.Forms forms) {
        boolean assigned = tool.equals("plan_assigned");
        if (forms.form("filters").containsKey("employee")) {
            a.remove("member");
            a.remove("ambiguous");
        }
        a.putAll(forms.form("filters"));
        if (cmd.equals("incomplete")) a.put("completed", "false");
        if (cmd.equals("all")) a.remove("completed");
        boolean weekly = "weekly".equals(a.get("period"));
        boolean incoming = "in".equals(a.get("direction"));
        var day = LocalDate.parse(a.getOrDefault("day", today().toString()));
        var rows = plansFor(u, day, weekly, assigned);
        if (assigned)
            rows.removeIf(
                    r ->
                            r.get("assigneeUserId") == null
                                    || !mine(u, r.get(incoming ? "assigneeUserId" : "ownerId")));
        if (a.containsKey("team")) {
            var members =
                    crm.memberDepartments(u, true).stream()
                            .filter(m -> str(m, "department").equals(a.get("team")))
                            .map(CardSupport::key)
                            .collect(Collectors.toSet());
            rows.removeIf(r -> !members.contains(executor(r)));
        }
        var employees = new LinkedHashMap<String, String>();
        for (var r : rows) employees.put(executor(r), str(r, "ownerName"));
        if (a.containsKey("member")) {
            // Include authorized staff with no assignments on the requested day.
            // A blank calendar must not turn a namesake into a unique person.
            var options = crm.dailyPlanAssignmentOptions(u);
            var departments = new LinkedHashMap<String, String>();
            if (options.get("employees") instanceof List<?> staff)
                for (Object o : staff)
                    if (o instanceof Map<?, ?> m
                            && a.get("member").equals(m.get("name"))
                            && (!a.containsKey("team")
                                    || a.get("team").equals(m.get("department")))) {
                        String id = m.get("id").toString();
                        employees.put(id, a.get("member"));
                        departments.put(id, m.get("department").toString());
                    }
            var matches =
                    employees.entrySet().stream()
                            .filter(e -> e.getValue().equals(a.get("member")))
                            .toList();
            if (matches.size() == 1) a.put("employee", matches.getFirst().getKey());
            else if (matches.isEmpty()) rows.clear();
            else {
                a.remove("employee");
                a.put("ambiguous", "true");
                var opts =
                        matches.stream()
                                .map(
                                        m ->
                                                opt(
                                                        m.getKey(),
                                                        m.getValue()
                                                                + " · "
                                                                + departments.getOrDefault(
                                                                        m.getKey(), "请核对部门")))
                                .toList();
                var choice = new Cards("有多位同名员工", Icon.plan, "请先选择要查看的成员");
                choice.form(
                        "filters", List.of(Field.select("employee", "员工", opts, "rows")), Map.of());
                choice.step("apply", "filters");
                return choice.build(draft(tool, a));
            }
            a.remove("ambiguous");
        }
        if (a.containsKey("employee") && !a.get("employee").equals("all"))
            rows.removeIf(r -> !executor(r).equals(a.get("employee")));
        String title =
                assigned
                        ? "我的指派记录"
                        : a.getOrDefault("team", "团队") + " · " + (weekly ? "本周计划" : "每日计划");
        var c = new Cards(title, Icon.plan, day.toString());
        if (tool.equals("team_progress")
                && !cmd.equals("incomplete")
                && !cmd.equals("all")
                && !truth(a, "drill")) {
            c.progress(
                    (int) rows.stream().filter(r -> yes(r.get("completed"))).count(), rows.size());
            var members = new ArrayList<Map<String, Object>>();
            employees.forEach(
                    (id, name) -> {
                        var own = rows.stream().filter(r -> executor(r).equals(id)).toList();
                        long n = own.stream().filter(r -> yes(r.get("completed"))).count();
                        if (!own.isEmpty())
                            members.add(
                                    Map.of(
                                            "id",
                                            id,
                                            "cells",
                                            Map.of(
                                                    "name",
                                                    name,
                                                    "done",
                                                    n + " / " + own.size(),
                                                    "progress",
                                                    Math.round(100.0 * n / own.size()))));
                    });
            c.records(
                    List.of(
                            new Column("name", "成员", "text"),
                            new Column("done", "已完成", "text"),
                            new Column("progress", "进度", "progress")),
                    members,
                    "table",
                    "暂无计划");
            c.buttons(
                    c.command("incomplete", "查看未完成计划", "primary", null, true),
                    c.change("all", "查看全部"));
        } else {
            if (tool.equals("team_progress")) a.put("drill", "true");
            var fields = new ArrayList<Field>();
            var defaults = new HashMap<String, String>();
            if (assigned) {
                fields.add(
                        Field.select(
                                "direction",
                                "指派方向",
                                List.of(opt("out", "我指派的"), opt("in", "指派给我")),
                                "segmented"));
                defaults.put("direction", incoming ? "in" : "out");
            } else {
                var options = new ArrayList<Option>();
                options.add(opt("all", "全部成员"));
                employees.forEach((id, n) -> options.add(opt(id, n)));
                fields.add(Field.select("employee", "负责人", options, "dropdown"));
                defaults.put(
                        "employee",
                        employees.containsKey(a.get("employee")) ? a.get("employee") : "all");
            }
            fields.add(
                    Field.select(
                            "period",
                            "计划周期",
                            List.of(opt("daily", "每日"), opt("weekly", "每周")),
                            "segmented"));
            defaults.put("period", weekly ? "weekly" : "daily");
            fields.add(
                    Field.select(
                            "completed",
                            "完成状态",
                            List.of(opt("all", "全部"), opt("false", "未完成"), opt("true", "已完成")),
                            "segmented"));
            defaults.put("completed", a.getOrDefault("completed", "all"));
            c.filters(fields, defaults);
            if (!"all".equals(a.getOrDefault("completed", "all")))
                rows.removeIf(r -> yes(r.get("completed")) != truth(a, "completed"));
            c.info("共 " + rows.size() + " 项", Icon.plan);
            var items = new ArrayList<Item>();
            for (var r : slice(a, rows, 3)) {
                boolean done = yes(r.get("completed"));
                items.add(
                        new Item(
                                str(r, "name"),
                                str(r, "ownerName")
                                        + (assigned ? " · 指派人 " + str(r, "assignerName") : ""),
                                List.of(
                                        c.detail(
                                                weekly ? "weeklyPlan.item" : "dailyPlan.item",
                                                key(r))),
                                List.of(
                                        new Tag(
                                                done ? "已完成" : "未完成",
                                                done ? "success" : "warning"))));
            }
            c.list(items, "list", "没有符合条件的计划");
            pages(c, a, rows.size(), 3);
        }
        return c.build(draft(tool, a));
    }

    Reply batch(ManagementUser u, Map<String, String> a, String cmd, AiInputs.Forms forms) {
        int count = Integer.parseInt(a.get("count"));
        String editingIndex = a.remove("_editingIndex");
        if ("open".equals(cmd) && editingIndex != null) cmd = "edit:" + editingIndex;
        if (cmd.startsWith("save:")) {
            int i = index(cmd);
            var v = forms.form("item");
            if (LocalDate.parse(v.get("day")).isBefore(today()) || v.get("name").length() > 120)
                throw new IllegalArgumentException("请输入今天或以后的日期，名称最多120字");
            a.put("name" + i, v.get("name"));
            a.put("day" + i, v.get("day"));
            if (i == count) count++;
        }
        if (cmd.startsWith("remove:")) {
            for (int i = index(cmd); i < count - 1; i++)
                for (String key : List.of("name", "day")) a.put(key + i, a.get(key + (i + 1)));
            count--;
            a.remove("name" + count);
            a.remove("day" + count);
        }
        a.put("count", "" + count);
        if (cmd.startsWith("edit:") || count == 0) {
            int i = count == 0 ? 0 : index(cmd);
            a.put("_editingIndex", Integer.toString(i));
            var c = new Cards(i == count ? "新增计划" : "编辑第 " + (i + 1) + " 项", Icon.edit, "仅更新草稿");
            c.form(
                    "item",
                    List.of(
                            Field.input("name", "计划名称", "text"),
                            Field.input("day", "计划日期", "date")),
                    Map.of(
                            "name",
                            a.getOrDefault("name" + i, ""),
                            "day",
                            a.getOrDefault("day" + i, a.getOrDefault("day", today().toString()))));
            c.buttons(
                    c.command("save:" + i, "保存草稿", "primary", null, true, "item"),
                    count == 0 ? c.change("cancel", "取消") : c.change("back", "返回清单"));
            return c.build(draft("plan_batch", a));
        }
        boolean commit = cmd.equals("confirm"),
                preview = cmd.equals("preview"),
                editing = !commit && !preview;
        var c =
                new Cards(
                        editing ? "待创建的每日计划" : preview ? "核对每日计划" : "每日计划",
                        Icon.plan,
                        "共 " + count + " 项");
        var items = new ArrayList<Item>();
        for (int i = 0; i < count; i++) {
            String name = a.get("name" + i);
            var day = LocalDate.parse(a.get("day" + i));
            if (!editing && (day.isBefore(today()) || name.length() > 120))
                throw new IllegalArgumentException("请先修改第 " + (i + 1) + " 项计划的日期或名称");
            var buttons = new ArrayList<String>();
            if (editing) {
                buttons.add(c.command("edit:" + i, "编辑", "link", Icon.edit, true));
                buttons.add(c.remove("remove:" + i, name));
            }
            if (commit) {
                var saved =
                        crm.addPlanItem(
                                PlanPeriod.DAILY,
                                u,
                                new DailyPlanItemInput(
                                        name, null, "", null, null, null, null, null, false, day));
                buttons.add(c.detail("dailyPlan.item", key(saved)));
            }
            items.add(new Item((i + 1) + "．" + name, day + " · 本人负责", buttons, List.of()));
        }
        c.list(items, editing ? "editable" : "list", "暂无计划");
        if (commit) return c.receipt("已创建 " + count + " 项每日计划");
        if (editing) {
            if (count < 20) c.buttons(c.command("edit:" + count, "再加一项", "link", Icon.add, true));
            c.step("preview");
        } else {
            c.facts(
                    List.of(
                            fact("内容", "未填写"),
                            fact("计划级别", "未填写"),
                            fact("关联客户", "未填写"),
                            fact("协助人", "未填写"),
                            fact("备注", "未填写")));
            c.confirm();
            a.put("ready", "true");
        }
        return c.build(draft("plan_batch", a));
    }
}
