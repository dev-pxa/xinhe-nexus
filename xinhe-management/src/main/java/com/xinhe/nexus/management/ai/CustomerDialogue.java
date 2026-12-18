package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;

import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;

/** Keep customer fields on the task, never reconstruct them from the masked transcript. */
final class CustomerDialogue {
    private static final Pattern PHONE =
            Pattern.compile(
                    "^(?:把(?:它|他|她)的)?(?:电话|手机(?:号)?)(?:补上|是|改为|改成|换成)?[，,：: ]*([0-9]{7,15})$");
    private static final Pattern TAIL =
            Pattern.compile(
                    "^(?:等等[，, ]*)?(?:电话|手机(?:号)?)?(?:最后|末尾|尾号)([一二两三四五六七八九1-9])?位?(?:是|改为|改成|换成)["
                            + " ]*([0-9]{1,9})(?:[，, ]*我刚说反了)?$");
    private static final Pattern SECOND =
            Pattern.compile(
                    "^(?:这个先放一边[，, ]*)?(?:再来|再建|另建|另外(?:建|登记)?)(?:一个|一家|个)(?:新?客户)?[，, ]*叫([^，,。！？"
                            + " ]{2,40})[。！]?$");
    private static final Pattern VISIT =
            Pattern.compile(
                    "^[^，,。]{0,20}客户(?:名)?叫([^，,。"
                        + " ]{2,40})[，,][^，,。]*(?:建|登记|录入)[^，,。]*[，,](?:再|然后|同时)?(?:给我|帮我)?(?:安排|添加|加个计划)(今天|明天|后天)((?:早上|上午|中午|下午|晚上)[^，,。]{1,70})[，,](?:顺便|再)?(?:让|叫|带上)([一-龥]{2,8}?)(?:一起去|一起|协助|同行)[。！]?$");

    record IndexedUpdate(int order, Map<String, String> values) {}

    // Numbered drafts use creation order, independent of the most recently active task.
    static IndexedUpdate indexed(String text) {
        var m =
                Pattern.compile("^第([一二两三四五六七八九十]|[1-9][0-9]?)(?:个|家|份)(?:客户|草稿)?(?:的)?(.+?)[。！]?$")
                        .matcher(text);
        if (!m.matches()) return null;
        var updates = new LinkedHashMap<String, String>();
        for (String clause : m.group(2).split("[，,；;]")) {
            var number = PHONE.matcher(clause.strip());
            var address =
                    Pattern.compile("^(?:地址(?:在|是|为|改成)?|住在|在|是)([^，。 ]{2,60}?)(?:的)?$")
                            .matcher(clause.strip());
            if (number.matches()) updates.put("phone", number.group(1));
            else if (address.matches()
                    && (clause.startsWith("地址")
                            || address.group(1).matches(".*(?:区|县|镇|市|街|号|路|楼|村|室)$")))
                updates.put("address", address.group(1));
            else return null;
        }
        String order = m.group(1);
        return new IndexedUpdate(
                Character.isDigit(order.charAt(0))
                        ? Integer.parseInt(order)
                        : "一二三四五六七八九十".indexOf(order.replace('两', '二')) + 1,
                updates);
    }

    static String second(Draft d, String text) {
        if (d == null || !d.tool().equals("customer_create")) return null;
        var m = SECOND.matcher(text);
        return m.matches() ? m.group(1) : null;
    }

    static Map<String, String> correction(Map<String, String> prior, String text) {
        String q = text.replaceFirst("[。！!]$", "");
        var phone = PHONE.matcher(q);
        var tail = TAIL.matcher(q);
        var fields = new LinkedHashMap<>(prior);
        if (q.matches(
                "^(?:这个是|是|来源是|来源)?老客户(?:介绍|推荐)(?:来的|的|过来的)?(?:[，,"
                        + " ]*(?:做|分类是|分类选)?工程(?:类|客户|的)?)?$")) {
            fields.put("source", "老客户推荐");
            if (q.contains("工程")) fields.put("category", "工程客户");
        } else if (q.matches("^(?:算|是|分类是|归到|归为|选)?(?:工程|零售)(?:类|客户|类客户)(?:吧|的)?$")) {
            fields.put("category", q.contains("工程") ? "工程客户" : "零售客户");
        } else if (q.matches("地址(?:在|是|为)[^，,。！？?]{2,80}")) fields.put("address",q.substring(3));
        else if (phone.matches()) fields.put("phone", phone.group(1));
        else if (tail.matches()) {
            String saved = prior.getOrDefault("phone", "");
            String digits = tail.group(2);
            String n = tail.group(1);
            if (!saved.matches("[0-9]{7,15}")
                    || digits.length() >= saved.length()
                    || n != null
                            && digits.length()
                                    != (Character.isDigit(n.charAt(0))
                                            ? Integer.parseInt(n)
                                            : "一二三四五六七八九".indexOf(n.replace('两', '二')) + 1))
                fields.remove("phone");
            else fields.put("phone", saved.substring(0, saved.length() - digits.length()) + digits);
        } else return null;
        return fields;
    }

    static Reply visit(
            BusinessTools tools,
            com.xinhe.nexus.management.auth.ManagementUser u,
            String text,
            LocalDate today) {
        var m = VISIT.matcher(text);
        if (!m.matches() || text.matches(".*(不要|不用|先别|别给|取消|不建).*")) return null;
        if (!tools.writable(u, "customer_create") || !tools.writable(u, "plan_create"))
            return Reply.say("需要新建客户和创建计划两项权限，请先核对可办理的业务。");
        String day = today.plusDays(List.of("今天", "明天", "后天").indexOf(m.group(2))).toString();
        var plan = new NextPlan(day, m.group(3), m.group(4));
        var reply = tools.prepare(u, "customer_create", Map.of("name", m.group(1)));
        return attach(reply, plan);
    }

    static Reply attach(Reply reply, NextPlan plan) {
        if (plan == null
                || reply.draft() == null
                || !reply.draft().tool().equals("customer_create")) return reply;
        var blocks = new ArrayList<>(reply.blocks());
        blocks.addFirst(
                text("先登记客户「" + reply.draft().args().get("name") + "」。客户提交成功后，另行核对关联计划和协助人。"));
        blocks.add(
                1,
                block(
                        "facts",
                        "后续安排",
                        Map.of(
                                "items",
                                List.of(
                                        fact("计划日期", plan.day()),
                                        fact("计划事项", plan.work()),
                                        fact("协助人", plan.collaborator().isBlank() ? "无" : plan.collaborator())))));
        return new Reply(blocks, reply.actions(), reply.draft().withPlan(plan));
    }

    static Reply next(List<Map<String, Object>> receipt, Draft d, long customerId) {
        var plan = d.nextPlan();
        var a = new LinkedHashMap<>(Map.of(
                        "name",
                        plan.work(),
                        "day",
                        plan.day(),
                        "period",
                        "daily",
                        "customer",
                        Long.toString(customerId),
                        "collaborator",
                        plan.collaborator()));
        if (plan.collaborator().isBlank()) a.remove("collaborator");
        var actions =
                List.of(
                        action("resume", "核对关联计划", "primary", List.of()),
                        action("cancel", "取消后续计划", "secondary", List.of()));
        receipt.add(
                text(
                        "客户已保存。"
                                + plan.day()
                                + " "
                                + plan.work()
                                + (plan.collaborator().isBlank() ? "" : "，协助人" + plan.collaborator())
                                + "。计划尚未提交。"));
        receipt.add(buttons(actions));
        return new Reply(receipt, actions, new Draft("plan_create", a, null, d.day()));
    }
}
