package com.xinhe.nexus.management.ai;

import tools.jackson.databind.*;

import java.util.*;
import java.util.stream.Stream;

/** Validate only the fields and option values offered on the signed, stored message. */
final class AiInputs {
    private AiInputs() {}

    record Forms(Map<String, Map<String, String>> data) {
        Map<String, String> form(String id) {
            return data.getOrDefault(id, Map.of());
        }

        Map<String, String> legacy() {
            var result = new LinkedHashMap<String, String>();
            data.values()
                    .forEach(
                            values ->
                                    values.forEach(
                                            (k, v) -> {
                                                if (result.putIfAbsent(k, v) != null)
                                                    throw new IllegalArgumentException("多个表单字段重复");
                                            }));
            return result;
        }
    }

    private static boolean visible(
            JsonNode rule, Map<String, Map<String, Object>> inputs, ObjectMapper json) {
        if (rule.isMissingNode()) return true;
        Object actual =
                inputs.getOrDefault(rule.path("formId").asString(), Map.of())
                        .get(rule.path("field").asString());
        boolean empty =
                actual == null
                        || actual.toString().isBlank()
                        || actual instanceof List<?> l && l.isEmpty();
        var value = rule.path("value");
        return switch (rule.path("operator").asString()) {
            case "eq" -> value.equals(json.valueToTree(actual));
            case "ne" -> !value.equals(json.valueToTree(actual));
            case "in" ->
                    value.valueStream().anyMatch(v -> v.asString().equals(String.valueOf(actual)));
            case "empty" -> empty;
            case "notEmpty" -> !empty;
            default -> throw new IllegalArgumentException("请更新表单");
        };
    }

    static Forms read(
            ObjectMapper json,
            JsonNode blocks,
            JsonNode formIds,
            Map<String, Map<String, Object>> inputs) {
        var forms = Objects.requireNonNullElse(inputs, Map.<String, Map<String, Object>>of());
        Set<String> allowed = new HashSet<>();
        formIds.forEach(id -> allowed.add(id.asString()));
        if (!allowed.containsAll(forms.keySet())) throw new IllegalArgumentException("提交的表单不匹配");
        var validated = new LinkedHashMap<String, Map<String, String>>();
        var leaves =
                blocks.valueStream()
                        .flatMap(
                                b ->
                                        "group".equals(b.path("type").asString())
                                                ? b.path("children").valueStream()
                                                : Stream.of(b));
        for (var block : leaves.toList()) {
            String id = block.path("id").asString();
            if (!allowed.remove(id)) continue;
            if (!"form".equals(block.path("type").asString()))
                throw new IllegalArgumentException("无效的表单");
            if (!visible(block.path("visibleWhen"), forms, json)) {
                if (forms.containsKey(id)) throw new IllegalArgumentException("隐藏表单不可提交");
                continue;
            }
            if (forms.get(id) == null) throw new IllegalArgumentException("请补全表单");
            var params = new LinkedHashMap<String, String>();
            validated.put(id, params);
            var values = new LinkedHashMap<>(forms.get(id));
            for (var f : block.path("fields")) {
                String key = f.path("key").asString();
                Object value = values.remove(key);
                if (f.path("readOnly").asBoolean()
                        && !json.valueToTree(value).equals(block.path("values").path(key)))
                    throw new IllegalArgumentException("只读字段已变化");
                boolean empty =
                        value == null
                                || value instanceof String s && s.isBlank()
                                || value instanceof List<?> l && l.isEmpty();
                if (empty) {
                    if (f.path("required").asBoolean())
                        throw new IllegalArgumentException("请填写" + f.path("label").asString());
                    continue;
                }
                String normalized = fieldValue(json, f, value);
                if (params.putIfAbsent(key, normalized) != null)
                    throw new IllegalArgumentException("多个表单字段重复");
            }
            if (!values.isEmpty()) throw new IllegalArgumentException("包含未展示的字段");
        }
        if (!allowed.isEmpty()) throw new IllegalArgumentException("表单已变化");
        return new Forms(validated);
    }

    static String fieldValue(ObjectMapper json, JsonNode f, Object value) {
        String error = "请检查" + f.path("label").asString();
        switch (f.path("kind").asString()) {
            case "select" -> {
                Set<String> choices = new HashSet<>();
                f.path("options").forEach(v -> choices.add(v.path("value").asString()));
                if (f.path("multiple").asBoolean() && value instanceof List<?> selected) {
                    if (!choices.containsAll(selected)
                            || new HashSet<>(selected).size() != selected.size())
                        throw new IllegalArgumentException(error);
                    return json.writeValueAsString(selected);
                }
                if (!(value instanceof String s)
                        || !choices.contains(s)
                        || f.path("multiple").asBoolean())
                    throw new IllegalArgumentException(error);
            }
            case "number" -> {
                if (!(value instanceof Number n)
                        || !Double.isFinite(n.doubleValue())
                        || f.has("min") && n.doubleValue() < f.path("min").asDouble()
                        || f.has("max") && n.doubleValue() > f.path("max").asDouble())
                    throw new IllegalArgumentException(error);
            }
            case "boolean" -> {
                if (!(value instanceof Boolean)) throw new IllegalArgumentException(error);
            }
            case "datetime" -> {
                try {
                    java.time.LocalDateTime.parse(value.toString());
                } catch (java.time.format.DateTimeParseException e) {
                    throw new IllegalArgumentException(error);
                }
            }
            case "date" -> {
                try {
                    java.time.LocalDate.parse(value.toString());
                } catch (java.time.format.DateTimeParseException e) {
                    throw new IllegalArgumentException(error);
                }
            }
            case "text", "tel", "textarea" -> {
                if (!(value instanceof String s) || s.length() > f.path("maxLength").asInt(2000))
                    throw new IllegalArgumentException(error);
                TurnContext.checkMessage(s);
            }
            default -> throw new IllegalArgumentException("不支持的表单控件");
        }
        return value.toString();
    }
}
