package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;
import static com.xinhe.nexus.management.ai.Cards.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.CrmService;
import com.xinhe.nexus.management.service.CrmService.PlanPeriod;

import java.time.*;
import java.util.*;
import java.util.stream.Collectors;

/** Generate prose from the same authorized rows as the metrics. No client-supplied totals. */
final class WorkReports extends BatchCards {
    static final String TOOL = "work_report";

    WorkReports(CrmService crm, Clock clock) {
        super(crm, clock);
    }

    private List<Map<String, Object>> plans(ManagementUser u, LocalDate day) {
        return new PlanCards(crm, clock)
                .plansFor(u, day, false, true).stream()
                        .filter(
                                r ->
                                        PlanCards.executor(r).equals("" + u.id())
                                                && !yes(r.get("completed")))
                        .toList();
    }

    private String titles(List<Map<String, Object>> rows) {
        return rows.stream()
                        .limit(4)
                        .map(r -> str(r, "name").replaceAll("1[3-9][0-9]{9}", "（号码已隐藏）"))
                        .collect(Collectors.joining("、"))
                + (rows.size() > 4 ? "等 " + rows.size() + " 项" : "");
    }

    private List<Item> items(List<Map<String, Object>> rows, String name, String detail) {
        return rows.stream()
                .map(
                        r ->
                                new Item(
                                        str(r, name),
                                        str(r, detail).replaceFirst("(?<=\\d)T(?=\\d)", " ")))
                .toList();
    }

    Reply report(ManagementUser u, Map<String, String> a, String cmd) {
        if (cmd.equals("report"))
            a.put(
                    "scope",
                    Set.of("week", "weeklyReport").contains(a.getOrDefault("scope", "today"))
                            ? "weeklyReport"
                            : "report");
        if (cmd.equals("tomorrow")) a.put("scope", "tomorrow");
        if (cmd.equals("details")) {
            if ("report".equals(a.get("scope"))) a.put("scope", "today");
            else if ("weeklyReport".equals(a.get("scope"))) a.put("scope", "week");
        }
        if (cmd.equals("short")) a.put("brief", "true");
        String scope = a.getOrDefault("scope", "today");
        boolean weekly = scope.equals("week") || scope.equals("weeklyReport");
        boolean prose = scope.equals("report") || scope.equals("weeklyReport");
        boolean plans = can(u, "plan:view"),
                customers = can(u, "customer:view"),
                contacts = customers && can(u, "followup:view");
        if (!plans && !customers) return Reply.say("暂无可汇总的计划或客户权限。");
        LocalDate day = today(),
                start = weekly ? day.with(DayOfWeek.MONDAY) : day,
                tomorrow = day.plusDays(1);
        String period = weekly ? start.format(DAY) + " 至 " + day.format(DAY) : day.format(DAY);
        List<Map<String, Object>> empty = List.of();
        var remaining = plans ? plans(u, day) : empty;
        var future = plans ? plans(u, tomorrow) : empty;
        a.put("_bound", join(remaining.stream().map(CardSupport::key).toList()));
        if (scope.equals("tomorrow")) {
            if (!plans) return Reply.say("没有查看计划的权限。");
            var c = new Cards("明日安排", Icon.schedule, tomorrow.format(DAY));
            c.list(
                    future.stream()
                            .map(
                                    r ->
                                            new Item(
                                                    str(r, "name"),
                                                    str(r, "customerName"),
                                                    List.of(),
                                                    List.of(new Tag("已安排", "success"))))
                            .toList(),
                    "list",
                    "明天还没有已排定的计划");
            if (!remaining.isEmpty()) {
                c.heading("今天未完成则顺延", Icon.clock, "");
                c.list(items(remaining, "name", "customerName"), "list", "暂无");
                if (can(u, "plan:edit"))
                    c.buttons(c.next("move", "调整日期"), c.route("dailyPlan.list", Map.of(), "查看明细"));
            }
            return c.build(draft(TOOL, a));
        }
        var completed = plans ? crm.finishedByMe(u, PlanPeriod.DAILY, start, tomorrow) : empty;
        var weeks =
                plans && weekly ? crm.finishedByMe(u, PlanPeriod.WEEKLY, start, tomorrow) : empty;
        var additions = customers ? crm.personalNewCustomers(u, start, tomorrow) : empty;
        var work = contacts ? crm.personalContacts(u, start, tomorrow) : empty;
        var due =
                contacts
                        ? crm.dueCustomers(u, day).stream()
                                .filter(r -> mine(u, r.get("ownerUserId")))
                                .toList()
                        : empty;
        long unique = work.stream().map(CardSupport::key).distinct().count();
        String planLine =
                plans
                        ? "完成 "
                                + completed.size()
                                + " 项每日计划"
                                + (weekly ? "、" + weeks.size() + " 项周计划" : "")
                                + "。"
                        : "";
        String customerLine =
                (customers ? "新增 " + additions.size() + " 家客户。" : "")
                        + (contacts ? "与 " + unique + " 家客户沟通 " + work.size() + " 次。" : "");
        if (prose) {
            var c = new Cards(weekly ? "本周工作总结" : "今日工作总结", Icon.edit, period);
            var text = (weekly ? "本周截至今天，" : "今天，") + planLine + customerLine;
            if (!truth(a, "brief")) {
                if (!completed.isEmpty()) text += "\n已完成：" + titles(completed) + "。";
                if (!remaining.isEmpty()) text += "\n今天待办：" + titles(remaining) + "。";
                if (!future.isEmpty()) text += "\n明天已安排：" + titles(future) + "。";
            }
            String id = c.paragraph(text);
            if (truth(a, "brief")) c.buttons(c.copy(id), c.next("details", "查看明细"));
            else c.buttons(c.copy(id), c.change("short", "再短一点"));
            return c.build(draft(TOOL, a));
        }
        var c = new Cards(weekly ? "本周工作总结" : "今日工作简报", Icon.chart, period);
        if (!weekly && plans) c.progress(completed.size(), completed.size() + remaining.size());
        var metrics = new ArrayList<Metric>();
        if (plans && weekly) metrics.add(new Metric("完成日计划", completed.size(), null));
        if (customers) metrics.add(new Metric("新增客户", additions.size(), null));
        if (contacts) {
            metrics.add(new Metric("跟进客户", unique, null));
            if (!weekly) metrics.add(new Metric("待回访", due.size(), null));
        }
        if (!metrics.isEmpty()) c.metrics(metrics);
        if (cmd.equals("details")) {
            if (plans) {
                c.heading("完成的每日计划", Icon.plan, "");
                c.list(items(completed, "name", "completedAt"), "list", "暂无已完成计划");
                if (weekly) {
                    c.heading("完成的周计划", Icon.schedule, "");
                    c.list(items(weeks, "name", "completedAt"), "list", "暂无已完成周计划");
                }
            }
            if (customers) {
                c.heading("新增客户", Icon.customer, "");
                c.list(items(additions, "customerName", ""), "compact", "暂无新增客户");
            }
            if (contacts) {
                c.heading("跟进记录", Icon.follow, "共 " + work.size() + " 次");
                c.list(items(work, "customerName", "occurredAt"), "list", "暂无沟通记录");
                c.heading("待回访", Icon.clock, "");
                c.list(items(due, "customerName", "dueAt"), "list", "暂无到期回访");
            }
        }
        if (weekly && plans) {
            c.heading("计划进展", Icon.plan, "");
            c.paragraph(planLine);
        }
        if (weekly && customers) {
            c.heading("客户跟进", Icon.customer, "");
            c.paragraph(customerLine);
        }
        if (!remaining.isEmpty()) {
            c.heading("今日剩余计划", Icon.plan, "");
            c.list(items(remaining, "name", "customerName"), "list", "已全部完成");
        }
        var buttons = new ArrayList<String>();
        buttons.add(c.next("report", weekly ? "生成汇报" : "生成总结"));
        if (!weekly && !remaining.isEmpty() && can(u, "plan:edit"))
            buttons.add(c.change("move", "移到明天"));
        buttons.add(
                c.command(
                        cmd.equals("details") ? "overview" : "details",
                        cmd.equals("details") ? "收起明细" : "查看明细",
                        "link",
                        null,
                        true));
        c.buttons(buttons.toArray(String[]::new));
        return c.build(draft(TOOL, a));
    }
}
