package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;

import com.xinhe.nexus.management.auth.ManagementUser;

import java.util.*;

/**
 * A cursor over immutable server-side instructions. Only a committed business receipt advances it.
 */
record TaskFlow(List<Step> steps, int index, String customerId, boolean pending) {
    record Step(String tool, String title, Map<String, String> args) {
        Step {
            args = Map.copyOf(args);
        }
    }

    TaskFlow {
        steps = List.copyOf(steps);
        if (steps.isEmpty() || steps.size() > 20 || index < 0 || index > steps.size())
            throw new IllegalArgumentException("办理步骤不完整");
    }

    Step current() {
        return steps.get(index);
    }

    static Reply start(BusinessTools tools, ManagementUser user, List<Step> steps) {
        if (steps.stream()
                .anyMatch(
                        s ->
                                !tools.writable(user, s.tool())
                                        || s.tool().equals("customer_change")
                                                && !CardSupport.can(
                                                        user, "customer:collaborator:edit")))
            return Reply.say("当前账号没有办理全部步骤的权限，请分开办理有权限的事项。本次没有提交。");
        var flow = new TaskFlow(steps, 0, null, true);
        boolean preview =
                steps.stream().map(Step::tool).distinct().count() > 1
                        || steps.stream().anyMatch(s -> s.args.containsKey("assignee"))
                        || steps.size() > 3;
        return preview
                ? flow.preview(tools.today(), "共 " + steps.size() + " 件事，将逐项核对。开始办理不会直接提交。")
                : flow.open(tools, user);
    }

    Reply preview(String today, String note) {
        var actions =
                List.of(
                        action("resume", index == 0 ? "开始办理" : "继续办理", "primary", List.of()),
                        action("cancel", index == 0 ? "取消" : "取消后续办理", "secondary", List.of()));
        var blocks = List.of(progress("waiting"), text(note), buttons(actions));
        return new Reply(
                blocks,
                actions,
                new Draft(current().tool(), current().args(), null, today)
                        .withFlow(new TaskFlow(steps, index, customerId, true)));
    }

    Reply revise(String text, String today) {
        if (!text.matches(".*第[一二三四五六七八九十两0-9]+(?:件|项|条|步).*")) return null;
        var changed = new ArrayList<>(steps);
        var removed = new TreeSet<Integer>(Comparator.reverseOrder());
        String unclear = "请按原序号说明，例如“第二件改到后天，第三件先不要了”。本次没有修改。";
        for (var part : text.split("[，,。；;]+")) {
            var m =
                    java.util.regex.Pattern.compile(
                                    "^(?:把|将|帮我把)?第([一二三四五六七八九十两]|[0-9]{1,2})(?:件|项|条|步)(?:事|计划)?(?:先)?(.*)$")
                            .matcher(part.strip());
            if (!m.matches()) return preview(today, unclear);
            String token = m.group(1).replace("两", "二");
            int pos =
                    Character.isDigit(token.charAt(0))
                            ? Integer.parseInt(token) - 1
                            : "一二三四五六七八九十".indexOf(token);
            if (pos < index) return preview(today, "已完成的事项不会改动。如需修改，请另行发起变更。");
            if (pos >= steps.size() || removed.contains(pos)) return preview(today, unclear);
            var old = steps.get(pos);
            if (m.group(2).matches("不要了?|取消了?|去掉|不用了?|不做了?|不办了?")) {
                if (old.tool.equals("customer_create") || old.tool.equals("oa_leave"))
                    return preview(today, "这一步关联了后续任务，请取消本次办理后重新说明。");
                removed.add(pos);
            } else {
                var date =
                        java.util.regex.Pattern.compile("^(?:改到|改成|改为|放到|挪到|移到|推到)(今天|明天|后天)$")
                                .matcher(m.group(2));
                if (!old.tool.equals("plan_create") || !date.matches())
                    return preview(today, unclear);
                var args = new LinkedHashMap<>(old.args);
                var day = TaskPlanner.day(date.group(1), java.time.LocalDate.parse(today));
                String before = args.put("day", day);
                changed.set(pos, new Step(old.tool, old.title.replace(before, day), args));
            }
        }
        for (int pos : removed) changed.remove(pos);
        if (changed.size() == index) return cancel();
        return new TaskFlow(changed, index, customerId, true).preview(today, "已更新待办清单，已完成的事项保持不变。");
    }

    Reply open(BusinessTools tools, ManagementUser user) {
        var step = current();
        var args = new LinkedHashMap<>(step.args());
        if (customerId != null) {
            if (step.tool().equals("customer_change")) args.put("_bound", customerId);
            if (step.tool().equals("plan_create")) args.put("customer", customerId);
        }
        var reply = tools.openStep(user, step.tool(), args);
        if (reply.draft() == null) return hold(reply.blocks(), tools.today(), "该步骤未提交，请核对后继续。");
        return new TaskFlow(steps, index, customerId, false).wrap(reply);
    }

    private Map<String, Object> progress(String state) {
        return block(
                "steps",
                "办理进度 · 已完成 " + index + " / " + steps.size(),
                Map.of(
                        "completed",
                        index,
                        "state",
                        state,
                        "items",
                        steps.stream().map(Step::title).map(TurnContext::mask).toList()));
    }

    Reply wrap(Reply reply) {
        if (reply.draft() == null || !current().tool().equals(reply.draft().tool())) return reply;
        if (customerId != null
                && !customerId.equals(
                        reply.draft()
                                .args()
                                .get(
                                        current().tool().equals("customer_change")
                                                ? "_bound"
                                                : "customer"))) {
            return interrupted(reply.draft().day(), "关联客户发生变化，本步骤未提交。");
        }
        var active = this;
        var args = reply.draft().args();
        if (current().tool().equals("customer_create") || current().tool().equals("plan_create")) {
            var title = current().title();
            var name = args.get("name");
            if (name != null && !name.isBlank()) {
                if (current().tool().equals("customer_create")) title = "登记客户 · " + name;
                else {
                    var oldName = current().args().get("name");
                    var oldDay = current().args().get("day");
                    if (oldName != null && oldDay != null)
                        title =
                                title.replace(oldDay, args.getOrDefault("day", oldDay))
                                        .replace(oldName, name);
                }
            }
            if (!title.equals(current().title())) {
                var revised = new ArrayList<>(steps);
                revised.set(index, new Step(current().tool(), title, args));
                active = new TaskFlow(revised, index, customerId, false);
            }
        }
        if (active.pending()) active = new TaskFlow(steps, index, customerId, false);
        var blocks = new ArrayList<>(reply.blocks());
        blocks.addFirst(
                active.progress(
                        reply.actions().stream().anyMatch(a -> "confirm".equals(a.get("id")))
                                ? "review"
                                : "editing"));
        return new Reply(blocks, reply.actions(), reply.draft().withFlow(active));
    }

    private Reply hold(List<Map<String, Object>> prefix, String day, String note) {
        var blocks = new ArrayList<>(prefix);
        blocks.removeIf(b -> "actions".equals(b.get("type")));
        blocks.add(progress("waiting"));
        blocks.add(text(note));
        var actions =
                List.of(
                        action("resume", "继续办理", "primary", List.of()),
                        action("cancel", "取消后续办理", "secondary", List.of()));
        blocks.add(buttons(actions));
        var draft =
                new Draft(current().tool(), current().args(), null, day)
                        .withFlow(new TaskFlow(steps, index, customerId, true));
        return new Reply(blocks, actions, draft);
    }

    Reply interrupted(String day, String reason) {
        return hold(List.of(status(reason, "warning")), day, "已完成的步骤会保留。继续时将重新核对当前步骤。");
    }

    Reply cancel() {
        return new Reply(
                List.of(
                        progress("cancelled"),
                        text(index == 0 ? CANCELLED : "已取消后续办理。已完成的 " + index + " 项保持不变。")),
                List.of(),
                null);
    }

    Reply advance(Draft draft, Reply receipt) {
        if (pending || !current().tool().equals(draft.tool()))
            throw new IllegalArgumentException("请先打开当前步骤核对");
        if (receipt.draft() != null) return wrap(receipt);
        if (receipt.blocks().stream()
                .noneMatch(b -> "status".equals(b.get("type")) && "success".equals(b.get("tone"))))
            return hold(receipt.blocks(), draft.day(), "没有收到完成回执，请重新核对。");
        String binding = customerId;
        if (draft.tool().equals("customer_create")) {
            if (!(receipt.blocks().getFirst().get("recordRef") instanceof Map<?, ?> ref)
                    || !Objects.toString(ref.get("recordId"), "").matches("[1-9][0-9]*"))
                throw new IllegalStateException("客户回执缺少关联信息");
            binding = ref.get("recordId").toString();
        }
        var next = new TaskFlow(steps, index + 1, binding, true);
        if (next.index < steps.size())
            return next.hold(
                    receipt.blocks(),
                    draft.day(),
                    "下一步是“" + TurnContext.mask(next.current().title()) + "”，尚未提交。");
        var blocks = new ArrayList<>(receipt.blocks());
        blocks.add(next.progress("done"));
        return new Reply(blocks, receipt.actions(), null);
    }
}
