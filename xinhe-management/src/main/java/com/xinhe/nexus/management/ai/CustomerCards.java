package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;
import static com.xinhe.nexus.management.ai.Cards.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.*;
import com.xinhe.nexus.management.service.CrmService.*;

import java.time.*;
import java.util.*;
import java.util.stream.Collectors;

final class CustomerCards extends CardSupport {
    CustomerCards(CrmService crm, Clock clock) {
        super(crm, clock);
    }

    List<Option> users(ManagementUser u) {
        var depts =
                crm.memberDepartments(u, false).stream()
                        .collect(
                                Collectors.groupingBy(
                                        CardSupport::key,
                                        Collectors.mapping(
                                                m -> str(m, "department"),
                                                Collectors.joining("、"))));
        var eligible = crm.eligibleUsers(u);
        java.util.function.Function<Map<String, Object>, String> describe =
                r -> str(r, "name") + " · " + depts.getOrDefault(key(r), "未分组");
        var duplicates =
                eligible.stream().collect(Collectors.groupingBy(describe, Collectors.counting()));
        return eligible.stream()
                .map(
                        r -> {
                            String name = describe.apply(r);
                            return opt(
                                    key(r),
                                    duplicates.get(name) > 1 ? name + " · 员工 " + key(r) : name);
                        })
                .toList();
    }

    Reply customers(ManagementUser u, Map<String, String> a, String cmd, AiInputs.Forms forms) {
        if (cmd.equals("clear")) a.clear();
        var owners = new ArrayList<Option>();
        owners.add(opt("all", "全部成员"));
        owners.addAll(users(u));
        var categories = new ArrayList<Option>();
        categories.add(opt("all", "全部分类"));
        crm.categories(u).forEach(r -> categories.add(opt(key(r), str(r, "categoryName"))));
        var favorites = List.of(opt("all", "不限"), opt("true", "已收藏"), opt("false", "未收藏"));
        a.putAll(forms.form("filters"));
        for (var k : List.of("owner", "category"))
            if (a.containsKey(k)) {
                var value = a.remove(k);
                String found = match(k.equals("owner") ? owners : categories, value);
                if (k.equals("category") && found.isEmpty())
                    found = match(categories, value + "客户");
                a.put(k + "Id", found);
            }
        var owner = a.getOrDefault("ownerId", "all");
        var category = a.getOrDefault("categoryId", "all");
        var fav = a.getOrDefault("favorite", "all");
        boolean invalid = owner.isBlank() || category.isBlank();
        if (cmd.equals("adjust") || invalid) {
            var c = new Cards("调整筛选", Icon.filter, "客户查询");
            if (invalid) c.notice("没有唯一匹配的负责人或分类，请选择。");
            c.form(
                    "filters",
                    List.of(
                            Field.select("ownerId", "负责人", owners, "dropdown"),
                            Field.select("categoryId", "客户分类", categories, "dropdown"),
                            Field.select("favorite", "收藏状态", favorites, "segmented")),
                    Map.of("ownerId", owner, "categoryId", category, "favorite", fav));
            c.buttons(
                    c.command("apply", "应用筛选", "primary", null, true, "filters"),
                    c.change("clear", "清除筛选"));
            return c.build(draft("customer_filter", a));
        }
        if (!owner.equals("all")) a.put("_ownerLabel", label(owners, owner));
        else a.remove("_ownerLabel");
        if (!category.equals("all")) a.put("_categoryLabel", label(categories, category));
        else a.remove("_categoryLabel");
        var rows =
                crm.customers(
                        u,
                        a.get("keyword"),
                        null,
                        owner.equals("all") ? null : Long.valueOf(owner),
                        category.equals("all") ? null : Long.valueOf(category),
                        fav.equals("all") ? null : truth(a, "favorite"));
        var c = new Cards("客户查询", Icon.customer, "找到 " + rows.size() + " 家客户");
        c.tags(
                List.of(
                        new Tag(label(owners, owner), "info"),
                        new Tag(label(categories, category), "info"),
                        new Tag(label(favorites, fav), "info")));
        c.buttons(c.command("adjust", "调整筛选", "link", Icon.filter, true));
        var items = new ArrayList<Map<String, Object>>();
        for (var r : slice(a, rows, 3)) {
            var phone = str(r, "phone");
            var item =
                    new LinkedHashMap<>(
                            new Item(
                                            str(r, "customerName"),
                                            str(r, "categoryPath")
                                                    + " · "
                                                    + str(r, "ownerName")
                                                    + (phone.length() >= 4
                                                            ? " · 尾号 "
                                                                    + phone.substring(
                                                                            phone.length() - 4)
                                                            : ""),
                                            c.detail("customer.detail", key(r)))
                                    .wire());
            if (yes(r.get("isFavorite"))) {
                item.put("icon", "favorite");
                item.put("iconTone", "warning");
            }
            items.add(item);
        }
        c.records(List.of(), items, "list", "没有匹配的客户，试试减少筛选条件。");
        pages(c, a, rows.size(), 3);
        c.buttons(c.change("clear", "清除筛选"));
        a.put("_shown", BatchCards.join(slice(a, rows, 3).stream().map(CardSupport::key).toList()));
        a.put("_matches", BatchCards.join(rows.stream().map(CardSupport::key).toList()));
        return c.build(draft("customer_filter", a));
    }

    Reply favorite(
            ManagementUser u,
            String tool,
            Map<String, String> a,
            Map<String, Object> customer,
            String cmd) {
        boolean set = tool.equals("customer_favorite");
        var id = key(customer);
        var name = str(customer, "customerName");
        boolean has =
                crm.customers(u, name, null, null, null, true).stream()
                        .anyMatch(r -> key(r).equals(id));
        var c = new Cards(set ? "收藏客户" : "取消收藏客户", set ? Icon.favorite : Icon.unfavorite, name);
        if (cmd.equals("confirm") || has == set) {
            if (has != set) crm.setFavorite(u, Long.parseLong(id), set);
            c.buttons(c.detail("customer.detail", id));
            var result = c.receipt((set ? "已收藏" : "已取消收藏") + name);
            if (set) result.blocks().getFirst().put("favoriteRef", id);
            return result;
        }
        c.facts(
                List.of(
                        fact("客户名称", name),
                        fact("客户编号", str(customer, "customerNo")),
                        Map.of(
                                "label",
                                "收藏状态",
                                "previous",
                                has ? "已收藏" : "未收藏",
                                "value",
                                set ? "已收藏" : "未收藏")));
        a.put("ready", "true");
        c.confirm();
        return c.build(draft(tool, a));
    }

    Reply transfer(
            ManagementUser u,
            Map<String, String> a,
            Map<String, Object> r,
            String cmd,
            AiInputs.Forms forms) {
        var options = users(u);
        var owners =
                options.stream().filter(o -> !o.value().equals(str(r, "ownerUserId"))).toList();
        var partners = options.stream().filter(o -> !o.value().equals("" + u.id())).toList();
        if (owners.isEmpty()) return Reply.say("当前没有其他可接收客户的负责人。");
        var c = new Cards("转交客户", Icon.customer, str(r, "customerName"));
        var values = forms.form("transfer");
        @SuppressWarnings("unchecked")
        var current = (List<Long>) r.get("collaboratorUserIds");
        boolean edit = can(u, "customer:collaborator:edit");
        if (!cmd.equals("preview") && !cmd.equals("confirm")) {
            var defaults = new LinkedHashMap<String, Object>();
            var owner = match(owners, a.get("owner"));
            if (!owner.isEmpty()) defaults.put("owner", owner);
            var fields = new ArrayList<Field>();
            fields.add(
                    Field.select("owner", "新负责人", owners, owners.size() > 6 ? "dropdown" : "rows"));
            if (edit) {
                fields.add(
                        new Field("partners", "协作人", "select", false, partners, "dropdown", true));
                var selected = new LinkedHashSet<>(current.stream().map(String::valueOf).toList());
                selected.remove(owner);
                if (a.containsKey("partners"))
                    for (var partner : a.get("partners").split("[、,，]")) {
                        var id = match(partners, partner.trim());
                        if (!id.isBlank()) selected.add(id);
                        else c.notice("请核对同名或未匹配的协作人");
                    }
                selected.remove("" + u.id());
                defaults.put("partners", selected);
            } else if (a.containsKey("partners")) return Reply.say("没有修改协作人的权限，未转交客户。");
            c.facts(List.of(fact("当前负责人", str(r, "ownerName"))));
            c.form("transfer", fields, defaults);
            c.step("preview", "transfer");
            return c.build(draft("customer_transfer", a));
        }
        if (cmd.equals("preview")) {
            a.put("newOwner", values.get("owner"));
            if (edit) a.put("partnerIds", values.getOrDefault("partners", "[]"));
        }
        var owner = a.get("newOwner");
        var selected =
                a.containsKey("partnerIds")
                        ? ids(a.get("partnerIds"))
                        : current.stream().map(String::valueOf).toList();
        if (owner.equals(str(r, "ownerUserId"))) throw new IllegalArgumentException("请选择不同的负责人");
        if (selected.contains(owner)) throw new IllegalArgumentException("新负责人不能同时为协作人");
        String partnerLabels =
                selected.stream().map(id -> label(options, id)).collect(Collectors.joining("、"));
        c.facts(
                List.of(
                        fact("客户名称", str(r, "customerName")),
                        fact("原负责人", str(r, "ownerName")),
                        fact("新负责人", label(options, owner)),
                        fact("协作人", partnerLabels.isBlank() ? "无" : partnerLabels)));
        if (cmd.equals("confirm")) {
            crm.transferCustomer(
                    u,
                    Long.parseLong(key(r)),
                    Long.parseLong(owner),
                    a.containsKey("partnerIds")
                            ? selected.stream().map(Long::valueOf).toList()
                            : null,
                    Integer.parseInt(a.get("version")));
            return c.receipt("客户已转交");
        }
        a.put("ready", "true");
        c.review(
                "确认转交给" + label(options, owner) + "？",
                str(r, "customerName") + " 将更换负责人，你可能失去该客户的查看权限。",
                "确认转交");
        var reply = c.build(draft("customer_transfer", a));
        reply.blocks()
                .getFirst()
                .put(
                        "recordRef",
                        Map.of(
                                "entity",
                                "customer",
                                "recordId",
                                key(r),
                                "name",
                                str(r, "customerName"),
                                "period",
                                ""));
        return reply;
    }

    Reply due(ManagementUser u, Map<String, String> a, String cmd, AiInputs.Forms forms) {
        a.putAll(forms.form("filters"));
        var filter = a.getOrDefault("due", "all");
        var rows =
                crm.dueCustomers(u, today()).stream()
                        .filter(
                                r ->
                                        filter.equals("all")
                                                || str(r, "dueAt").startsWith(today().toString())
                                                        == filter.equals("today"))
                        .toList();
        var c = new Cards("待跟进客户", Icon.follow, "共 " + rows.size() + " 家");
        c.filters(
                List.of(
                        Field.select(
                                "due",
                                "回访时间",
                                List.of(opt("all", "全部"), opt("today", "今日"), opt("overdue", "逾期")),
                                "segmented")),
                Map.of("due", filter));

        var items = new ArrayList<Item>();
        for (var r : slice(a, rows, 3)) {
            boolean late = !str(r, "dueAt").startsWith(today().toString());
            var buttons = new ArrayList<String>();
            buttons.add(c.detail("customer.detail", key(r)));
            if (can(u, "followup:create"))
                buttons.add(c.command("note:" + key(r), "记跟进", "link", Icon.follow, false));
            items.add(
                    new Item(
                            str(r, "customerName"),
                            str(r, "dueAt") + " · " + str(r, "nextAction"),
                            buttons,
                            List.of(new Tag(late ? "已逾期" : "今日", late ? "error" : "info"))));
        }
        c.list(items, "list", "没有待跟进的客户");
        pages(c, a, rows.size(), 3);
        var reply = c.build(draft("follow_due", a));
        if (rows.size() == 1) {
            var only = rows.getFirst();
            reply.blocks()
                    .getFirst()
                    .put(
                            "recordRef",
                            Map.of(
                                    "entity",
                                    "customer",
                                    "recordId",
                                    key(only),
                                    "name",
                                    str(only, "customerName"),
                                    "period",
                                    ""));
        }
        return reply;
    }

    Reply follow(
            ManagementUser u,
            Map<String, String> a,
            Map<String, Object> r,
            String cmd,
            AiInputs.Forms forms) {
        boolean eligible = can(u, "plan:create") && mine(u, r.get("ownerUserId"));
        var methods =
                List.of(
                        opt("ONLINE", "线上"),
                        opt("VISIT", "拜访"),
                        opt("PHONE", "电话"),
                        opt("OTHER", "其他"));
        var c = new Cards("登记跟进", Icon.follow, str(r, "customerName"));
        if (!cmd.equals("confirm") && !cmd.equals("preview")) {
            var fields =
                    new ArrayList<>(
                            List.of(
                                    Field.input("content", "沟通内容", "textarea"),
                                    Field.select("method", "跟进方式", methods, "dropdown"),
                                    Field.input("occurred", "跟进日期", "date")));
            var values = new LinkedHashMap<String, Object>();
            values.put("content", a.getOrDefault("content", ""));
            values.put("occurred", today().toString());
            String method = a.getOrDefault("method", "");
            for (var m : methods)
                if (m.label().equals(method) || m.value().equals(method))
                    values.put("method", m.value());
            if (eligible) {
                fields.add(
                        new Field(
                                "createPlan",
                                "同时创建关联计划",
                                "boolean",
                                true,
                                List.of(),
                                "checkbox",
                                false));
                values.put("createPlan", !a.containsKey("returnDue"));
            } else c.notice("仅能为本人负责的客户并具备计划创建权限时联建计划。本次仅登记跟进。");
            c.form("follow", fields, values);
            if (eligible) {
                c.form(
                        "plan",
                        List.of(
                                Field.input("name", "计划名称", "text"),
                                Field.input("when", "下次联系时间", "datetime")),
                        Map.of(
                                "name",
                                a.getOrDefault("nextAction", "回访" + str(r, "customerName")),
                                "when",
                                a.getOrDefault("nextActionAt", "").replace(' ', 'T')));
                c.whenChecked("plan", "follow", "createPlan");
            }
            c.buttons(
                    c.next(
                            "preview",
                            "下一步",
                            eligible ? new String[] {"follow", "plan"} : new String[] {"follow"}),
                    a.containsKey("returnDue")
                            ? c.change("backDue", "返回清单")
                            : c.change("cancel", "取消"));
            return c.build(draft("follow_plan", a));
        }
        if (cmd.equals("preview")) {
            a.putAll(forms.form("follow"));
            a.putAll(forms.form("plan"));
        }
        var occurred = LocalDate.parse(a.get("occurred"));
        if (occurred.isAfter(today())) throw new IllegalArgumentException("跟进日期不能晚于今天");
        boolean with = truth(a, "createPlan");
        c.facts(
                List.of(
                        fact("客户", str(r, "customerName")),
                        fact("沟通内容", a.get("content")),
                        fact("跟进日期", occurred),
                        fact("跟进方式", label(methods, a.get("method"))),
                        fact("客户反馈", "未填写"),
                        fact("报价摘要", "未填写"),
                        fact("报价金额", "未填写"),
                        fact("客户承诺", "未填写")));
        LocalDateTime when = with ? LocalDateTime.parse(a.get("when")) : null;
        if (with) {
            if (!eligible || when.isBefore(LocalDateTime.now(clock)))
                throw new IllegalArgumentException("请核对客户归属、计划权限和下次联系时间");
            c.heading("关联每日计划", Icon.plan, "本人负责");
            c.facts(
                    List.of(
                            fact("计划名称", a.get("name")),
                            fact("联系时间", when.toString().replace('T', ' ')),
                            fact("计划级别", "未填写"),
                            fact("协助人", "未填写"),
                            fact("备注", "未填写")));
        }
        if (cmd.equals("confirm")) {
            var id = Long.valueOf(key(r));
            long contactId =
                    crm.addFollowup(
                            u,
                            id,
                            new FollowupInput(
                                    occurred.atTime(LocalTime.now(clock).withNano(0)).toString(),
                                    a.get("method"),
                                    a.get("content"),
                                    null,
                                    null,
                                    null,
                                    null,
                                    with ? a.get("name") : null,
                                    with ? a.get("when") : null));
            String linked = null;
            if (with) {
                var created =
                        crm.addPlanItem(
                                PlanPeriod.DAILY,
                                u,
                                new DailyPlanItemInput(
                                        a.get("name"),
                                        null,
                                        "联系时间 " + when.toLocalTime(),
                                        id,
                                        null,
                                        null,
                                        null,
                                        null,
                                        false,
                                        when.toLocalDate()));
                if (created == null || !(created.get("id") instanceof Number planId))
                    throw new IllegalStateException("未能保存关联计划");
                crm.linkVisit(u, id, contactId, planId.longValue(), when);
                linked = planId.toString();
            }
            boolean offer = !with && eligible && Workflows.allowed(u, "follow_schedule");
            var detail = c.detail("customer.detail", key(r));
            if (offer) c.buttons(c.next("schedule", "安排回访"), detail);
            else c.buttons(detail);
            var receipt = c.receipt(with ? "跟进和计划均已保存" : "已保存跟进记录");
            if (offer)
                receipt =
                        new Reply(
                                receipt.blocks(),
                                receipt.actions(),
                                FollowActions.afterSave(
                                        key(r), str(r, "customerName"), contactId, today(), null));
            receipt.blocks()
                    .getFirst()
                    .put(
                            "recordRef",
                            Map.of(
                                    "entity",
                                    "customer",
                                    "recordId",
                                    key(r),
                                    "name",
                                    str(r, "customerName"),
                                    "period",
                                    ""));
            if (linked != null)
                receipt.blocks()
                        .getFirst()
                        .put(
                                "linkedPlan",
                                Map.of("id", linked, "when", when.toString(), "customer", key(r)));
            return receipt;
        }
        a.put("ready", "true");
        c.confirm();
        return c.build(draft("follow_plan", a));
    }
}
