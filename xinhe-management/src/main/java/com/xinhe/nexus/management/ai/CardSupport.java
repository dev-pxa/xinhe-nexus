package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;
import static com.xinhe.nexus.management.ai.Cards.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.*;
import com.xinhe.nexus.management.service.CrmService.*;

import tools.jackson.databind.ObjectMapper;

import java.time.*;
import java.util.*;

abstract class CardSupport {
    final CrmService crm;
    final Clock clock;
    private static final ObjectMapper JSON = new ObjectMapper();

    CardSupport(CrmService crm, Clock clock) {
        this.crm = crm;
        this.clock = clock;
    }

    LocalDate today() {
        return LocalDate.now(clock);
    }

    static boolean can(ManagementUser user, String permission) {
        return user.roles().contains("COMPANY_ADMIN")
                || user.permissions().contains("*")
                || user.permissions().contains("crm:" + permission);
    }

    static String str(Map<String, Object> row, String key) {
        return Objects.toString(row.get(key), "");
    }

    static boolean yes(Object value) {
        return Boolean.TRUE.equals(value) || "1".equals(String.valueOf(value));
    }

    static boolean mine(ManagementUser u, Object id) {
        return Long.toString(u.id()).equals(String.valueOf(id));
    }

    static Option opt(String k, String v) {
        return new Option(k, v);
    }

    static List<String> ids(String raw) {
        return raw == null || raw.isBlank()
                ? List.of()
                : JSON.readTree(raw).valueStream().map(v -> v.asString()).toList();
    }

    static String label(List<Option> values, String key) {
        return values.stream()
                .filter(o -> o.value().equals(key))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("选项已变化，请重新选择"))
                .label();
    }

    static String match(List<Option> values, String value) {
        if (value == null || value.isBlank()) return "";
        var matches =
                values.stream()
                        .filter(o -> o.label().equals(value) || o.label().startsWith(value + " · "))
                        .toList();
        return matches.size() == 1 ? matches.getFirst().value() : "";
    }

    static boolean truth(Map<String, String> args, String k) {
        return "true".equals(args.get(k));
    }

    static String key(Map<String, Object> row) {
        return str(row, "id");
    }

    Draft draft(String tool, Map<String, String> args) {
        return new Draft(tool, Map.copyOf(args), null, today().toString());
    }

    static int index(String cmd) {
        return Integer.parseInt(cmd.substring(cmd.indexOf(':') + 1));
    }

    static int page(Map<String, String> args) {
        return Integer.parseInt(args.getOrDefault("page", "0"));
    }

    static <T> List<T> slice(Map<String, String> a, List<T> rows, int size) {
        int page = Math.min(page(a), Math.max(0, (rows.size() - 1) / size));
        return rows.stream().skip((long) page * size).limit(size).toList();
    }

    static void pages(Cards c, Map<String, String> a, int total, int size) {
        if (total <= size) return;
        int last = (total - 1) / size, p = Math.min(page(a), last);
        var buttons = new ArrayList<String>();
        if (p > 0) buttons.add(c.change("page:" + (p - 1), "上一页"));
        if (p < last) buttons.add(c.change("page:" + (p + 1), "下一页"));
        c.buttons(buttons.toArray(String[]::new));
    }
}
