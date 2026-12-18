package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;
import static com.xinhe.nexus.management.ai.Cards.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.CrmService;

import java.time.*;
import java.util.*;
import java.util.stream.Collectors;

final class CustomerChanges extends BatchCards {
    static final String TOOL = "customer_change";
    static final Map<String, String> TITLES =
            Map.of(
                    "category",
                    "调整客户分类",
                    "transfer",
                    "转交客户",
                    "add",
                    "添加协作人",
                    "remove",
                    "移除协作人",
                    "replace",
                    "替换协作人");

    CustomerChanges(CrmService crm, Clock clock) {
        super(crm, clock);
    }

    List<Candidate> find(ManagementUser u, Map<String, String> a, boolean visit) {
        var terms = new ArrayList<>(split(a.get("customer")));
        // A model may already have removed the exceptions from the names it returns.
        // Resolve them against visible records for the exclusion check, never as defaults.
        if (!terms.isEmpty())
            for (var except : split(a.get("exclude")))
                if (!terms.contains(except)) terms.add(except);
        var bound = split(a.get("_bound"));
        var rows =
                crm.customers(
                        u, null, null, "mine".equals(a.get("range")) ? u.id() : null, null, null);
        var result = new ArrayList<Candidate>();
        var matched = new HashSet<String>();
        for (var r : rows) {
            String name = str(r, "customerName");
            if (!bound.isEmpty() && !bound.contains(key(r))) continue;
            if (!terms.isEmpty()) {
                var matches = terms.stream().filter(name::contains).toList();
                if (matches.isEmpty()) continue;
                matched.addAll(matches);
            }
            String reason = visit && !mine(u, r.get("ownerUserId")) ? "只能为本人负责的客户安排回访" : null;
            result.add(
                    new Candidate(
                            key(r),
                            name,
                            name + " · " + str(r, "customerNo") + " · " + str(r, "ownerName"),
                            version(r),
                            reason));
        }
        if (!matched.containsAll(terms)) throw new IllegalArgumentException("未能匹配所有客户，请核对名称或重新选择");
        if (!bound.isEmpty()) result.sort(Comparator.comparingInt(r -> bound.indexOf(r.id())));
        return result;
    }

    private String people(List<Option> opts, Collection<String> ids) {
        if (ids.isEmpty()) return "无";
        return ids.stream().map(id -> label(opts, id)).collect(Collectors.joining("、"));
    }

    Reply render(ManagementUser u, Map<String, String> a, String cmd, AiInputs.Forms forms) {
        var mode = a.getOrDefault("mode", "");
        check(TITLES.containsKey(mode), "请说明要修改客户分类、转交负责人还是增减协作人");
        boolean category = mode.equals("category"), transfer = mode.equals("transfer");
        if (!category)
            check(
                    can(u, transfer ? "customer:owner:edit" : "customer:collaborator:edit"),
                    "无权调整对应客户人员");
        var rows = find(u, a, false);
        if (cmd.equals("batchNext")) nextBatch(a, rows);
        var picker = select(TOOL, a, rows, cmd, forms, "选择客户", Icon.customer, false);
        if (picker != null) return picker;
        var chosen = take(rows, selected(a));
        var c =
                new Cards(
                        TITLES.get(mode),
                        transfer || category ? Icon.customer : Icon.employee,
                        chosen.size() + " 家客户");
        var options =
                category
                        ? crm.categories(u).stream()
                                .map(r -> opt(key(r), str(r, "categoryName")))
                                .toList()
                        : new CustomerCards(crm, clock).users(u);
        var candidates =
                options.stream()
                        .filter(o -> category || transfer || !o.value().equals("" + u.id()))
                        .toList();
        boolean multiple = !category && !transfer;
        if (candidates.isEmpty()) return Reply.say("当前没有可选的分类或人员。");
        if (cmd.equals("settings")) {
            String value = forms.form("settings").get("value");
            a.put("_value", multiple ? join(ids(value)) : value);
        }
        var values = split(a.get("_value"));
        if (values.isEmpty()) {
            var names = split(a.get(category ? "category" : "person"));
            var proposed =
                    names.stream()
                            .map(n -> match(candidates, n))
                            .filter(v -> !v.isBlank())
                            .toList();
            if (proposed.size() == names.size() && (multiple || proposed.size() == 1))
                values = proposed;
        }
        boolean settings =
                !Set.of("settings", "confirm", "review").contains(cmd)
                        && !(cmd.equals("resume") && stage(a).equals("preview"));
        String title =
                category
                        ? "新分类"
                        : transfer
                                ? "新负责人"
                                : mode.equals("remove")
                                        ? "移除协作人"
                                        : mode.equals("replace") ? "仅保留以下协作人" : "新增协作人";
        if (settings) {
            Object initial = multiple ? values : values.isEmpty() ? null : values.getFirst();
            c.form(
                    "settings",
                    List.of(
                            new Field(
                                    "value",
                                    title,
                                    "select",
                                    true,
                                    candidates,
                                    "dropdown",
                                    multiple)),
                    initial == null ? Map.of() : Map.of("value", initial));
        }
        if (cmd.equals("confirm")) check(stage(a).equals("preview"), "请重新核对客户");
        var diff = new ArrayList<List<String>>();
        var next = new TreeMap<Long, List<Long>>();
        var unchanged = new ArrayList<String>();
        var representatives = new LinkedHashMap<String, Integer>();
        for (var row : chosen) representatives.merge(row.name(), 1, Integer::sum);
        String valueName = values.isEmpty() ? "请选择" : people(candidates, values);
        for (var row : chosen) {
            long id = Long.parseLong(row.id());
            var r = crm.customer(u, id);
            check(version(r) == row.version(), "客户资料有变化，请重新核对");
            var partners =
                    ((List<?>) r.get("collaboratorUserIds"))
                            .stream().map(String::valueOf).sorted().toList();
            var after = new LinkedHashSet<>(partners);
            String before =
                    category
                            ? str(r, "categoryName")
                            : transfer ? str(r, "ownerName") : people(options, partners);
            boolean changed;
            if (category || transfer) {
                if (transfer && !values.isEmpty() && partners.contains(values.getFirst()))
                    return Reply.say(row.name() + " 的新负责人已是协作人，请先核对协作关系。");
                changed = !values.contains(str(r, category ? "categoryId" : "ownerUserId"));
            } else {
                if (!mode.equals("remove") && values.contains(str(r, "ownerUserId")))
                    return Reply.say(row.name() + " 的负责人不能同时作为协作人。");
                if (mode.equals("replace")) after.clear();
                if (mode.equals("remove")) after.removeAll(values);
                else after.addAll(values);
                changed = !after.equals(new LinkedHashSet<>(partners));
                if (changed && after.contains(String.valueOf(u.id())))
                    return Reply.say("当前账号不能设为协作人，请核对 " + row.name() + " 的协作关系。");
            }
            if (!changed && !values.isEmpty()) {
                unchanged.add(row.name());
                continue;
            }
            diff.add(
                    List.of(
                            representatives.get(row.name()) > 1 ? row.label() : row.name(),
                            before,
                            values.isEmpty()
                                    ? "请选择"
                                    : multiple ? people(options, after) : valueName));
            next.put(id, after.stream().map(Long::valueOf).toList());
        }
        if (diff.isEmpty() && !settings)
            return done(c, TOOL, a, "本批 " + chosen.size() + " 家客户已符合要求，无需修改。", 0);
        if (transfer) c.info("协作人保持不变。转交后，你可能失去查看权限。", Icon.employee);
        if (!unchanged.isEmpty()) c.notice(String.join("、", unchanged) + " 无需修改。");
        if (settings) {
            // The live form may change before review. Only show the current data here.
            table(
                    c,
                    List.of("客户名称", category ? "当前分类" : transfer ? "负责人" : "原协作人"),
                    diff.stream().map(row -> row.subList(0, 2)).toList());
            c.buttons(c.next("settings", "核对变更", "settings"), c.change("cancel", "取消"));
            return step(c, TOOL, a, "settings");
        }
        check(!values.isEmpty(), "请选择分类或人员");
        if (!cmd.equals("confirm")) {
            exclusions(c, a, rows);
            table(
                    c,
                    List.of(
                            "客户名称",
                            category ? "原分类" : transfer ? "原负责人" : "原协作人",
                            transfer ? "新负责人" : "调整后"),
                    diff);
            String names = diff.stream().map(List::getFirst).collect(Collectors.joining("、"));
            if (transfer)
                c.review(
                        "确认将 " + diff.size() + " 家客户转交给" + valueName + "？",
                        names + " 将更换负责人。你可能无法继续查看这些客户。",
                        "确认转交");
            else if (mode.equals("remove") || mode.equals("replace"))
                c.review("确认" + TITLES.get(mode) + "？", names + " 的协作关系将变更，被移除的人可能失去查看权限。", "确认变更");
            else c.confirm();
            a.put("_value", join(values));
            a.put("_label", valueName);
            return step(c, TOOL, a, "preview");
        }
        check(valueName.equals(a.get("_label")), "分类或人员已经变化，请重新选择");
        var versions =
                chosen.stream()
                        .collect(Collectors.toMap(r -> Long.valueOf(r.id()), Candidate::version));
        next.forEach(
                (id, partners) -> {
                    if (transfer)
                        crm.transferCustomer(
                                u, id, Long.parseLong(valuesOf(a)), null, versions.get(id));
                    else
                        crm.changeCustomerFields(
                                u,
                                id,
                                versions.get(id),
                                category ? Long.valueOf(valuesOf(a)) : null,
                                category ? null : partners);
                });
        var receipt = new Cards("客户处理结果", Icon.customer, "");
        receipt.buttons(receipt.route("customer.list", Map.of(), "查看客户"));
        return done(receipt, TOOL, a, "已完成" + TITLES.get(mode) + "，共 " + diff.size() + " 家", diff.size());
    }

    private static String valuesOf(Map<String, String> a) {
        return a.get("_value");
    }
}
