package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;

import com.xinhe.nexus.management.auth.ManagementUser;

import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;

/**
 * A date in a change request is the destination. Resolve the source from the last displayed page
 * and check it against current data before every preview.
 */
final class PlanDialogue {
    private static final Pattern ORDINAL =
            Pattern.compile(
                    "^(?:那|看看|看下|再看看)?第([一二两三四五六七八九十]|[1-9][0-9]?)(?:个|条|项)(?:呢|具体是干嘛的|是什么|的详情|详情|具体内容|是做什么的)?$");
    private static final Pattern MOVE =
            Pattern.compile(
                    "^(?:算了[，,"
                        + " ]*)?(?:把|将)?(.*?)(?:帮我)?(?:改到|挪到|移到|推迟到|改成|还是|换到)(今天|明天|后天)?(?:吧)?[，,"
                        + " ]*((?:早上|上午|中午|下午|晚上)(?:[一二两三四五六七八九十0-9]+点半?)?)?(?:再?去|吧)?$");
    private static final Pattern PICK =
            Pattern.compile("^([^，, ]{2,15}?)(?:的|那条|那个|的那个)(?:[，, ]+([^，, ]+?)(?:那个|那条|的)?别动)?$");

    static Reply follow(
            BusinessTools tools, ManagementUser user, Draft draft, String text, LocalDate today) {
        var page = draft.page();
        String q = text.strip().replaceFirst("[。！？?!]+$", "");
        var order = ORDINAL.matcher(q);
        if (order.matches()) {
            String n = order.group(1);
            int i =
                    Character.isDigit(n.charAt(0))
                            ? Integer.parseInt(n) - 1
                            : "一二三四五六七八九十".indexOf(n.replace('两', '二'));
            if (i < 0 || i >= page.ids().size()) return Reply.say("当前页没有这一项，请重新查看计划列表。");
            String id = page.ids().get(i);
            var detail =
                    tools.prepare(user, "plan_detail", Map.of("period", page.period(), "id", id));
            var state =
                    new Draft(
                            "plan_detail",
                            Map.of("period", page.period(), "id", id),
                            null,
                            today.toString());
            return attach(detail, state, page, id);
        }
        var pick = PICK.matcher(q);
        if (draft.tool().equals("plan_edit")
                && draft.selection() != null
                && draft.selection().selected().isEmpty()
                && pick.matches()) {
            var ids =
                    draft.selection().candidates().stream()
                            .filter(
                                    c ->
                                            c.blocked() == null
                                                    && c.name().contains(pick.group(1))
                                                    && (pick.group(2) == null
                                                            || !c.name().contains(pick.group(2))))
                            .map(Candidate::id)
                            .toList();
            if (ids.size() != 1) return tools.picker(user, draft);
            var reply = tools.select(user, draft, ids, Map.of());
            return attach(reply, reply.draft(), page, ids.getFirst());
        }
        var move = MOVE.matcher(q);
        if (!move.matches() || move.group(2) == null && move.group(3) == null) return null;
        String hint = move.group(1).replaceFirst("(?:那条|那个|这条|这个|那项|这项|的)$", "");
        if (hint.matches(".*(别|不|不要|除了|另外|全都|全部|所有).*")) return Reply.say("请先选定一条计划，再调整时间。");
        var scope = new LinkedHashMap<String, String>();
        scope.put("period", page.period());
        scope.put("targetDate", page.date());
        var available =
                tools.visibleCandidates(user, "plan_edit", scope).stream()
                        .filter(c -> page.ids().contains(c.id()))
                        .toList();
        // Only inherit edits for an explicit reference to the same item.
        boolean same = hint.isBlank() && page.focus() != null;
        if (!same && hint.isBlank()) return Reply.say("要调整哪一条计划？请告诉我名称或列表中的位置。");
        var targets =
                available.stream()
                        .filter(c -> same ? c.id().equals(page.focus()) : c.name().contains(hint))
                        .toList();
        if (same
                && draft.selection() != null
                && !draft.selection().candidates().containsAll(targets))
            return Reply.say("原计划已变化，请重新查询后核对。");
        if (same && draft.tool().equals("plan_edit")) {
            for (var k : List.of("day", "content"))
                if (draft.args().containsKey(k)) scope.put(k, draft.args().get(k));
        }
        if (move.group(2) != null)
            scope.put(
                    "day",
                    today.plusDays(List.of("今天", "明天", "后天").indexOf(move.group(2))).toString());
        if (move.group(3) != null) scope.put("content", move.group(3));
        var next =
                new Draft(
                        "plan_edit",
                        scope,
                        null,
                        today.toString(),
                        new Selection(targets, List.of(), false));
        if (targets.size() != 1 || targets.getFirst().blocked() != null)
            return tools.picker(
                    user,
                    next.withPage(new PlanPage(page.date(), page.period(), page.ids(), null)));
        String id = targets.getFirst().id();
        var result = tools.select(user, next, List.of(id), Map.of());
        return attach(result, result.draft(), page, id);
    }

    private static Reply attach(Reply reply, Draft state, PlanPage page, String id) {
        if (state == null) return reply;
        return new Reply(
                reply.blocks(),
                reply.actions(),
                state.withPage(new PlanPage(page.date(), page.period(), page.ids(), id)));
    }
}
