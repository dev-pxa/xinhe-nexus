package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.CrmService;

import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

final class Workflows extends BatchCards {
    private final PlanChanges plans;
    private final CustomerChanges customers;
    private final FollowActions contacts;
    private final WorkReports work;

    Workflows(CrmService crm, Clock clock) {
        super(crm, clock);
        plans = new PlanChanges(crm, clock);
        customers = new CustomerChanges(crm, clock);
        contacts = new FollowActions(crm, clock);
        work = new WorkReports(crm, clock);
    }

    static boolean supports(String tool) {
        return Set.of(
                        "plan_adjust",
                        "customer_change",
                        "customer_inactive",
                        "follow_correct",
                        "follow_schedule",
                        "work_report")
                .contains(tool);
    }

    static boolean allowed(ManagementUser u, String tool) {
        return switch (tool) {
            case "plan_adjust" -> can(u, "plan:view");
            case "customer_change" -> can(u, "customer:view") && can(u, "customer:edit");
            case "follow_correct" ->
                    can(u, "customer:view") && can(u, "followup:view") && can(u, "followup:create");
            case "follow_schedule" ->
                    can(u, "customer:view")
                            && can(u, "followup:view")
                            && can(u, "plan:create")
                            && can(u, "plan:view");
            case "customer_inactive" -> can(u, "customer:view") && can(u, "followup:view");
            case "work_report" -> can(u, "plan:view") || can(u, "customer:view");
            default -> true;
        };
    }

    Reply open(ManagementUser u, String tool, Map<String, String> a) {
        return render(u, tool, a, "open", EMPTY);
    }

    Reply act(ManagementUser u, Draft d, String cmd, AiInputs.Forms forms) {
        check(today().toString().equals(d.day()), "日期已变，请重新核对");
        var a = new LinkedHashMap<>(d.args());
        if (cmd.startsWith("page:")) a.put("page", "" + index(cmd));
        if (cmd.equals("move") && d.tool().equals("work_report"))
            return move(u, a, today().plusDays(1));
        if (stage(a).equals("done")) {
            if (cmd.equals("resume") && a.containsKey("_remaining")) cmd = "batchNext";
            if (!cmd.equals("batchNext")) return Reply.say("该批次已经提交，请重新查询剩余记录。");
        }
        return render(u, d.tool(), a, cmd, forms);
    }

    private Reply render(
            ManagementUser u,
            String tool,
            Map<String, String> a,
            String cmd,
            AiInputs.Forms forms) {
        check(allowed(u, tool), "没有办理该事项的权限");
        return switch (tool) {
            case "plan_adjust" -> plans.render(u, a, cmd, forms);
            case "customer_change" -> customers.render(u, a, cmd, forms);
            case "customer_inactive" -> contacts.inactive(u, a, cmd, forms);
            case "follow_correct" -> contacts.correct(u, a, cmd, forms);
            case "follow_schedule" -> contacts.schedule(u, a, cmd, forms);
            case "work_report" -> work.report(u, a, cmd);
            default -> throw new IllegalArgumentException("无法继续办理");
        };
    }

    private Reply move(ManagementUser u, Map<String, String> a, LocalDate date) {
        if (split(a.get("_bound")).isEmpty()) return Reply.say("没有可改期的剩余计划。");
        return open(
                u,
                "plan_adjust",
                new LinkedHashMap<>(
                        Map.of(
                                "_bound",
                                a.get("_bound"),
                                "day",
                                date.toString(),
                                "mode",
                                "move",
                                "completed",
                                "false",
                                "range",
                                "all")));
    }

    static int ordinal(String number) {
        return number.matches("[0-9]{1,3}")
                ? Integer.parseInt(number)
                : "〇一二三四五六七八九十".indexOf(number.replace("两", "二"));
    }

    static Map<String, LocalDate> adjustments(
            List<String> chosen, Map<String, String> a, String text, LocalDate now) {
        var updates = new LinkedHashMap<String, LocalDate>();
        var number = Pattern.compile("第([一二两三四五六七八九十]|[0-9]{1,2})(?:个|条|项)");
        for (String part : text.split("[，,。；;]")) {
            part = part.strip();
            if (part.isEmpty()) continue;
            var day = WorkflowLanguage.day(part, now);
            if (day == null) return Map.of();
            var pos = number.matcher(part);
            if (pos.find()) {
                int index = ordinal(pos.group(1)) - 1;
                if (index < 0
                        || index >= chosen.size()
                        || pos.find()
                        || updates.put(chosen.get(index), day) != null) return Map.of();
            } else if (part.matches("^(另外|其他|其它|剩下|其余).*")) {
                if (updates.isEmpty()) return Map.of();
                for (var id : chosen) updates.putIfAbsent(id, day);
            } else if (part.matches(".*(全部|都|一起).*") || chosen.size() == 1) {
                if (!updates.isEmpty()) return Map.of();
                for (var id : chosen) updates.put(id, day);
            } else {
                var name =
                        Pattern.compile("^(?:把)?(.+?)(?:那条|那个)?(?:还是)?(?:放|挪|移到|改到|安排)")
                                .matcher(part);
                if (!name.find()) return Map.of();
                var targets =
                        chosen.stream()
                                .filter(
                                        id ->
                                                a.getOrDefault("_name" + id, "")
                                                        .contains(name.group(1)))
                                .toList();
                if (targets.size() != 1 || updates.put(targets.getFirst(), day) != null)
                    return Map.of();
            }
        }
        return updates;
    }

    static boolean sameCustomer(String text, String customer) {
        if (customer.isBlank()) return false;
        if (text.matches(".*(另外|别家|改成|换成|转给|和.+一起|不是|不要).*")) return false;
        // Resolve a name at the start, or a time and a pronoun without a second name.
        var named =
                Pattern.compile("^(?:给|和|跟|帮我给)?([^，。]{2,20}?)(?:说|约了|约好|周[一二三四五六日天]|明天|后天)")
                        .matcher(text);
        if (named.find() && customer.startsWith(named.group(1))) return true;
        return text.matches(
                "^(?:那就|就|帮我|给他|跟他|和他|帮我给他|给她|给这家|这个客户|下次|那)?(?:[下本这]?周[一二三四五六日天]|星期[一二三四五六日天]|明天|后天|今天)[上下晚早中午零一二两三四五六七八九十点半分0-9"
                    + " :：]*(?:再)?(?:回访|联系|聊)(?:他|她|这家|一下|一次)?(?:吧|，帮我(?:放|记)到计划里)?$");
    }

    Reply follow(ManagementUser u, Draft d, String text) {
        if (!today().toString().equals(d.day())) return null;
        String q = text.replaceFirst("[。！!？?]$", "").strip();
        var a = new LinkedHashMap<>(d.args());
        if (d.tool().equals("work_report")) {
            if (q.matches(".*(短一点|短点|精简|简短).*")) {
                a.put("brief", "true");
                return render(u, d.tool(), a, "report", EMPTY);
            }
            if (q.matches(".*(生成总结|写成|发群|发到.*群|写.*汇报).*")) return act(u, d, "report", EMPTY);
            if (q.matches(".*(没完成|没做完|剩下|没干完).*(挪|移|放|安排|改到).*")
                    && WorkflowLanguage.day(q, today()) != null)
                return move(u, a, WorkflowLanguage.day(q, today()));
        }
        if (d.tool().equals("plan_list")
                && d.page() != null
                && q.matches(".*(这几条|这批|这一页|这些).*(改期|挪|移到|都做完了|级别|优先级|复制).*")
                && !q.matches(".*(不|别|除了|删除).*")) {
            var page = d.page();
            if (page.ids().isEmpty()) return Reply.say("当前页没有计划，请先查询。");
            var next = new LinkedHashMap<String, String>();
            next.put("_bound", join(page.ids()));
            if (page.date() != null) next.put("sourceDay", page.date());
            if (page.period() != null) next.put("period", page.period());
            next.put("range", "all");
            WorkflowLanguage.normalize("plan_adjust", q, next, today());
            return open(u, "plan_adjust", next);
        }
        if (d.tool().equals("plan_adjust") && !stage(a).equals("done")) {
            var when = WorkflowLanguage.day(q, today());
            if (when != null
                    && "move".equals(a.get("mode"))
                    && q.matches(".*(放|挪|改到|移到|安排).*")
                    && !q.matches(".*(别|不要|不挪|不改|新增|新建).*")) {
                var chosen = new ArrayList<>(selected(a));
                if (chosen.isEmpty()) return null;
                var changes = adjustments(chosen, a, q, today());
                if (changes.isEmpty()) return Reply.say("没能确定每项的日期，请按卡片里的序号说明，或在卡片中逐项设置日期。");
                changes.forEach((id, value) -> a.put("d" + id, value.toString()));
                if (chosen.stream()
                        .anyMatch(id -> !a.containsKey("d" + id) && !a.containsKey("day")))
                    return render(u, d.tool(), a, "open", EMPTY);
                return render(u, d.tool(), a, "review", EMPTY);
            }
        }
        if (d.tool().equals("customer_change")
                && q.matches(".*(原来|之前|原有).*(留着|保留|别.*没|不变).*")
                && Set.of("replace", "add").contains(a.getOrDefault("mode", ""))) {
            a.put("mode", "add");
            return open(u, d.tool(), a);
        }
        if (d.tool().equals("customer_inactive")
                || (d.tool().equals("follow_schedule") && stage(a).equals("saved"))
                || d.tool().equals("customer_filter")
                || d.tool().equals("customer_list")) {
            boolean visit =
                    q.matches(".*(回访|再联系|安排联系|再聊.*计划).*") && !q.matches(".*(查|看|几天没|不要|不想|取消).*");
            boolean change =
                    q.matches(".*(一起跟|协作人|转给|转交|改成.*客户|都算.*客户).*") && !q.matches(".*(不要|别再|取消).*");
            if (!change && !visit) return null;
            boolean saved = d.tool().equals("follow_schedule");
            if (saved && (!visit || !sameCustomer(q, a.getOrDefault("_customerName", ""))))
                return null;
            var pool =
                    saved
                            ? split(a.get("_bound"))
                            : split(a.get(q.matches(".*(所有|全部符合|所有符合).*") ? "_matches" : "_shown"));
            if (pool.isEmpty()) return Reply.say("当前没有可继续办理的客户，请重新筛选。");
            var first = Pattern.compile("前([一二两三四五六七八九十]|[0-9]{1,2})家").matcher(q);
            if (first.find()) {
                int count = ordinal(first.group(1));
                if (count <= 0 || count > pool.size()) return Reply.say("当前页没有这么多客户，请先核对范围。");
                pool = pool.subList(0, count);
            }
            var next = new LinkedHashMap<String, String>();
            next.put("_bound", join(pool));
            if (q.matches(".*(前.+家|都|全部|这些|剩下).*")) next.put("range", "all");
            var except = Pattern.compile("除了?([^，,。]+?)(?:以外|之外|，|,)").matcher(q);
            if (except.find()) next.put("exclude", except.group(1));
            if (visit) {
                if (saved) {
                    next.put("_root", a.get("_root"));
                    next.put("_customerName", a.getOrDefault("_customerName", ""));
                }
                var appointment = WorkflowLanguage.appointment(q, today());
                if (appointment != null) next.put("nextActionAt", appointment);
                return open(u, "follow_schedule", next);
            }
            String mode =
                    q.matches(".*(转给|转交).*")
                            ? "transfer"
                            : q.matches(".*(改成|都算).*客户.*")
                                    ? "category"
                                    : q.matches(".*(移除|去掉).*")
                                            ? "remove"
                                            : q.matches(".*(只留|替换).*") ? "replace" : "add";
            next.put("mode", mode);
            var name =
                    Pattern.compile("(?:加上?|转给|转交给?|改成|都算|移除|去掉)([^，。]+?)(?:一起跟|作为协作人|吧|$)")
                            .matcher(q);
            if (name.find())
                next.put(mode.equals("category") ? "category" : "person", name.group(1));
            return open(u, "customer_change", next);
        }
        return null;
    }
}
