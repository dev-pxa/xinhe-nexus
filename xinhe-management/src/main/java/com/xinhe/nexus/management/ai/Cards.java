package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;

import java.util.*;

/** Typed presentation primitives. Only this projection layer creates v1 wire maps. */
final class Cards {
    enum Icon {
        plan,
        customer,
        employee,
        follow,
        approval,
        favorite,
        filter,
        edit,
        delete,
        add,
        chart,
        clock,
        schedule,
        unfavorite
    }

    record Option(String value, String label) {}

    record Field(
            String key,
            String label,
            String kind,
            boolean required,
            List<Option> options,
            String appearance,
            boolean multiple) {
        static Field input(String key, String label, String kind) {
            return new Field(key, label, kind, true, List.of(), "", false);
        }

        static Field select(String key, String label, List<Option> options, String appearance) {
            return new Field(key, label, "select", true, options, appearance, false);
        }
    }

    record Metric(String label, long value, String actionId) {}

    record Column(String key, String label, String format) {}

    record Tag(String label, String tone) {}

    record Item(String title, String description, List<String> actionIds, List<Tag> tags) {
        Item(String title, String description, String... actions) {
            this(title, description, List.of(actions), List.of());
        }

        Map<String, Object> wire() {
            return Map.of(
                    "id",
                    id(),
                    "title",
                    title,
                    "description",
                    description,
                    "cells",
                    Map.of(),
                    "actionIds",
                    actionIds,
                    "tags",
                    tags);
        }
    }

    private final List<Map<String, Object>> blocks = new ArrayList<>(), actions = new ArrayList<>();
    private final Set<String> actionIds = new HashSet<>();
    private final Map<String, Map<String, Object>> forms = new LinkedHashMap<>();

    Cards(String title, Icon icon, String subtitle) {
        heading(title, icon, subtitle);
    }

    void heading(String title, Icon icon, String subtitle) {
        blocks.add(
                block(
                        "heading",
                        title,
                        Map.of("title", title, "subtitle", subtitle, "icon", icon.name())));
    }

    void info(String message, Icon icon) {
        blocks.add(
                block(
                        "notice",
                        message,
                        Map.of("title", message, "tone", "info", "icon", icon.name())));
    }

    String paragraph(String value) {
        var b = text(value);
        blocks.add(b);
        return b.get("id").toString();
    }

    void success(String title) {
        blocks.add(status(title, "success"));
    }

    String copy(String target) {
        return register(
                Map.of(
                        "id",
                        "copy",
                        "kind",
                        "local",
                        "target",
                        target,
                        "operation",
                        "copy",
                        "label",
                        "复制总结",
                        "style",
                        "primary"));
    }

    void whenEqual(String key, String depends, String field, String value) {
        forms.get(key)
                .put(
                        "visibleWhen",
                        Map.of(
                                "formId",
                                depends,
                                "field",
                                field,
                                "operator",
                                "eq",
                                "value",
                                value));
    }

    void review(String title, String description, String ok) {
        var key = next("confirm", "确认提交");
        actions.getLast()
                .put(
                        "confirm",
                        Map.of(
                                "title",
                                title,
                                "content",
                                description,
                                "okText",
                                ok,
                                "cancelText",
                                "取消",
                                "tone",
                                "warning"));
        buttons(key, change("cancel", "取消"));
    }

    void notice(String msg) {
        blocks.add(block("notice", msg, Map.of("title", msg, "tone", "warning")));
    }

    void facts(List<Map<String, Object>> items) {
        blocks.add(block("facts", "核对信息", Map.of("items", items)));
    }

    void progress(int count, int total) {
        String title = "已完成 " + count + " / " + total + " 项";
        blocks.add(
                block(
                        "progress",
                        title,
                        Map.of(
                                "current",
                                count,
                                "total",
                                total,
                                "title",
                                title,
                                "description",
                                total == 0 ? "暂无计划" : (total - count) + " 项未完成",
                                "appearance",
                                "circle")));
    }

    void metrics(List<Metric> metrics) {
        blocks.add(block("metrics", "事项统计", Map.of("items", metrics)));
    }

    void tags(List<Tag> tags) {
        blocks.add(block("tags", "筛选条件", Map.of("items", tags)));
    }

    void records(List<Column> cols, List<Map<String, Object>> rows, String mode, String empty) {
        blocks.add(
                block(
                        "records",
                        empty,
                        Map.of(
                                "columns",
                                cols,
                                "rows",
                                rows,
                                "appearance",
                                mode,
                                "emptyText",
                                empty)));
    }

    void list(List<Item> rows, String mode, String empty) {
        records(List.of(), rows.stream().map(Item::wire).toList(), mode, empty);
    }

    void form(String key, List<Field> fields, Map<String, ?> values) {
        var f = block("form", "请补充信息", Map.of("fields", fields, "values", values));
        f.put("id", key);
        if (forms.putIfAbsent(key, f) != null) throw new IllegalArgumentException("表单重复");
        blocks.add(f);
    }

    void filters(List<Field> fields, Map<String, ?> values) {
        form("filters", fields, values);
        forms.get("filters").put("selectActionId", change("filter", "筛选", "filters"));
    }

    void whenChecked(String key, String depends, String field) {
        forms.get(key)
                .put(
                        "visibleWhen",
                        Map.of("formId", depends, "field", field, "operator", "eq", "value", true));
    }

    private String register(Map<String, Object> action) {
        String key = action.get("id").toString();
        if (!actionIds.add(key)) throw new IllegalArgumentException("重复操作");
        actions.add(action);
        return key;
    }

    String command(
            String key, String label, String style, Icon icon, boolean replace, String... refs) {
        if (!forms.keySet().containsAll(List.of(refs))) throw new IllegalArgumentException("表单不存在");
        var a = new LinkedHashMap<>(action(key, label, style, List.of(refs)));
        if (icon != null) a.put("icon", icon.name());
        if (replace) a.put("update", "replace");
        return register(a);
    }

    String next(String key, String label, String... refs) {
        return command(key, label, "primary", null, false, refs);
    }

    String change(String key, String label, String... refs) {
        return command(key, label, "secondary", null, true, refs);
    }

    String remove(String key, String target) {
        String cmd = command(key, "移除", "danger", Icon.delete, true);
        actions.getLast()
                .put(
                        "confirm",
                        Map.of(
                                "title",
                                "移除这项计划？",
                                "content",
                                "仅从本次草稿移除「" + target + "」。其余计划保留，核对提交后才会创建。",
                                "okText",
                                "确认移除",
                                "cancelText",
                                "取消",
                                "tone",
                                "warning"));
        return cmd;
    }

    String route(String route, Map<String, String> params, String label) {
        return register(
                Map.of(
                        "id",
                        id(),
                        "kind",
                        "navigate",
                        "label",
                        label,
                        "routeKey",
                        route,
                        "params",
                        params));
    }

    String detail(String route, String ref) {
        return route(route, Map.of("id", ref), "查看详情");
    }

    void buttons(String... ids) {
        if (!actionIds.containsAll(List.of(ids))) throw new IllegalArgumentException("操作不存在");
        blocks.add(block("actions", "操作", Map.of("actionIds", List.of(ids))));
    }

    void step(String key, String... refs) {
        buttons(next(key, "下一步", refs), change("cancel", "取消"));
    }

    void confirm() {
        buttons(next("confirm", "确认提交"), change("cancel", "取消"));
    }

    Reply receipt(String text) {
        blocks.addFirst(status(text, "success"));
        return new Reply(blocks, actions, null);
    }

    Reply build(Draft draft) {
        if (draft != null
                && ("preview".equals(draft.args().get("_step"))
                        || "done".equals(draft.args().get("_step"))))
            blocks.sort(Comparator.comparing(b -> "actions".equals(b.get("type"))));
        return new Reply(blocks, actions, draft);
    }
}
