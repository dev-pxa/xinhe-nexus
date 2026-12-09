package com.xinhe.nexus.management.ai;

import java.util.Map;
import java.util.regex.Pattern;

/** Explicit operations constrain tool selection; ambiguous conversation stays with the agent. */
final class TurnIntent {
    private static final Pattern ASSIGN =
            Pattern.compile("(?:指派|分配|交给|安排给)(?:给|员工|同事|由)?[：:：\\s]*[「“\"]?([^，。；、！？\\s”」\"]*)");
    private static final Pattern SELF =
            Pattern.compile("(?:我自己|自己负责|自己完成|由我负责|指派给我(?:自己)?(?:[，。！\\s]|$))");

    static String tool(String text, AiView.Draft prior) {

        String entity =
                text.matches("(?s).*(计划|待办).*")
                        ? "plan"
                        : text.contains("跟进")
                                ? "follow"
                                : text.matches("(?s).*(员工|系统账号|用户|同事).*")
                                        ? "user"
                                        : text.contains("客户") ? "customer" : null;
        if (entity != null && text.matches("(?s).*(怎么|如何|怎样).*(创建|新建|修改|指派|操作|使用|删除|查询).*"))
            return "system_help";
        if (text.matches("(?s).*(勾掉|放回待办|标为|标记为|设为.*完成|恢复.*待办).*")) return "plan_completion";
        if (text.matches("(?s).*(上次|之前|最近).*(怎么说|说了什么|跟进).*")) return "follow_list";
        if (text.matches("(?s).*(哪几件事没做|都安排了啥|哪些.*没做|查我的待办).*")
                || "plan".equals(entity) && text.contains("还有哪")) return "plan_list";
        if (entity == null && text.matches("(?s).*(回访|电话).*删.*")) entity = "plan";
        if (entity == null && text.contains("地址") && text.matches("(?s).*(错|改).*"))
            entity = "customer";
        if (entity != null && !text.matches("(?s).*(不要|暂不|别|不用)(创建|新建|删除|修改).*")) {
            if (text.matches(
                    "(?s).*(新建|新增|创建|建一[条个份项]|帮我建|添加|加个|加到|记到|安排个|档案建起来|开个.*账号|记一下.*跟进).*"))
                return entity.equals("follow") ? "follow_add" : entity + "_create";
            if (text.matches("(?s).*(删除|删了|删掉).*")) return entity + "_delete";
            if (text.matches("(?s).*(改为|修改|改名|改成|改一下).*") && !entity.equals("follow"))
                return entity + "_edit";
            if (("customer".equals(entity) || "plan".equals(entity))
                    && text.matches("(?s).*(详情|档案|资料).*")) return entity + "_detail";
            if (text.matches("(?s).*(查|看看|有哪些|哪些.*没|安排了).*")) return entity + "_list";
        }
        return prior == null ? null : prior.tool();
    }

    static String confirmation(String text) {
        String value = text.replaceAll("[，。！!、,\\s]", "");
        return switch (value) {
            case "取消", "算了", "算了留着吧", "留着吧", "先不办了", "不用了" -> "取消";
            case "对记上吧", "记上吧", "确认", "确认提交", "确认删除", "确认创建" ->
                    value.startsWith("确认") ? value : "确认";
            default -> null;
        };
    }

    static void assignee(String text, Map<String, String> args, AiView.Draft prior) {
        // A model-supplied ID or department must never settle an ambiguous name.
        args.remove("assignee");
        var m = ASSIGN.matcher(text);
        if (text.matches("(?s).*(不用|不需(?:要)?|不必|无需|不要|取消)指派.*")) return;
        String raw = null;
        while (m.find()) raw = m.group(1);
        var before = Pattern.compile("(?:给|让)([^，。\\s]{2,12}?)(?:安排|负责|办理)").matcher(text);
        if (raw == null && before.find()) raw = before.group(1);
        if (raw != null) {
            if (!raw.matches("我(自己)?|本人|自己")) args.put("assignee", raw.isBlank() ? "请选择员工" : raw);
        } else if (prior != null && !SELF.matcher(text).find()) {
            var saved = prior.args().get("assignee");
            if (saved != null) {
                var department =
                        Pattern.compile(
                                        "([^，。\\s]{1,24}?(?:组|部|科|处))(?:的|那个|那位)*"
                                                + Pattern.quote(saved))
                                .matcher(text);
                args.put(
                        "assignee",
                        department.find() ? saved + " · " + department.group(1) : saved);
            }
        }
    }
}
