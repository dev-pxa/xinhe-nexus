package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;

import java.util.*;

/** A receipt is built only after a successful write, never from a candidate's old label. */
record OperationResult(String id, String title, String result) {
    static OperationResult from(Candidate c, String tool, Reply committed) {
        String action =
                switch (tool) {
                    case "plan_delete", "user_delete" -> "已删除";
                    case "follow_add" -> "已添加跟进";
                    case "plan_completion" -> value(committed, "当前状态", "状态已更新");
                    case "plan_edit" -> value(committed, "业务日期", "已更新");
                    default -> "已更新";
                };
        return new OperationResult(c.id(), value(committed, "名称", c.name()), action);
    }

    private static String value(Reply reply, String name, String fallback) {
        for (var b : reply.blocks())
            if ("facts".equals(b.get("type")) && b.get("items") instanceof List<?> facts)
                for (var item : facts)
                    if (item instanceof Map<?, ?> fact && name.equals(fact.get("label")))
                        return Objects.toString(fact.get("value"), fallback);
        return fallback;
    }

    static Map<String, Object> table(List<OperationResult> results) {
        return block(
                "records",
                "办理结果",
                Map.of(
                        "columns",
                        List.of(
                                Map.of("key", "name", "label", "记录"),
                                Map.of("key", "result", "label", "办理结果")),
                        "rows",
                        results.stream()
                                .map(
                                        r ->
                                                Map.of(
                                                        "id",
                                                        r.id(),
                                                        "cells",
                                                        Map.of(
                                                                "name",
                                                                r.title(),
                                                                "result",
                                                                r.result())))
                                .toList()));
    }
}
