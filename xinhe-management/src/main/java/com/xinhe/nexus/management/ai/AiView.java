package com.xinhe.nexus.management.ai;

import static java.util.Map.entry;

import java.util.*;

final class AiView {
    private AiView() {}

    static String id() {
        return UUID.randomUUID().toString();
    }

    static Map<String, Object> block(String type, String fallback, Map<String, ?> body) {
        var out = new LinkedHashMap<String, Object>(body);
        out.put("id", id());
        out.put("type", type);
        out.put("fallback", fallback);
        return out;
    }

    static Map<String, Object> text(String value) {
        return block("text", value, Map.of("text", value));
    }

    static Map<String, Object> status(String value, String tone) {
        return block("status", value, Map.of("title", value, "tone", tone));
    }

    static Map<String, Object> fact(String label, Object value) {
        return Map.of("label", label, "value", Objects.toString(value, "—"));
    }

    static Map<String, Object> action(String key, String label, String style, List<String> forms) {
        return Map.of(
                "kind",
                "command",
                "id",
                key,
                "label",
                label,
                "style",
                style,
                "handle",
                id(),
                "formIds",
                forms,
                "expiresAt",
                java.time.Instant.now().plusSeconds(1800).toString());
    }

    static Map<String, Object> buttons(List<Map<String, Object>> actions) {
        return block(
                "actions",
                "操作",
                Map.of("actionIds", actions.stream().map(a -> a.get("id")).toList()));
    }

    record Reply(List<Map<String, Object>> blocks, List<Map<String, Object>> actions, Draft draft) {
        static Reply say(String text) {
            return new Reply(List.of(AiView.text(text)), List.of(), null);
        }
    }

    record Candidate(String id, String name, String label, int version, String blocked) {}

    record Selection(List<Candidate> candidates, List<String> selected, boolean ready) {}

    record Draft(
            String tool,
            Map<String, String> args,
            Integer version,
            String day,
            Selection selection) {
        Draft(String tool, Map<String, String> args, Integer version, String day) {
            this(tool, args, version, day, null);
        }
    }

    static Map<String, Object> message(String id, String conversation, String role, Reply reply) {
        return Map.ofEntries(
                entry("schemaVersion", 1),
                entry("id", id),
                entry("conversationId", conversation),
                entry("taskId", conversation),
                entry("role", role),
                entry("revision", 1),
                entry("createdAt", java.time.Instant.now().toString()),
                entry("blocks", reply.blocks()),
                entry("actions", reply.actions()));
    }
}
