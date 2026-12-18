package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.ManagementException;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import tools.jackson.databind.*;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.*;

/** All mutations run under the owning conversation lock. Saved input is never a command. */
final class DraftStore {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final BusinessTools tools;

    DraftStore(JdbcTemplate db, ObjectMapper json, BusinessTools tools) {
        this.db = db;
        this.json = json;
        this.tools = tools;
    }

    record Patch(String messageId, long revision, Map<String, Map<String, Object>> values) {}

    static final String FRESH =
            """
SELECT created_at>=TIMESTAMPADD(SECOND,-COALESCE(CAST(body_json->>'$.lifecycle.validSeconds' AS SIGNED),1800),NOW(3))
AND NOT EXISTS (SELECT 1 FROM ai_task_draft d WHERE d.message_id=m.id AND d.confirmation_expires_at<=NOW(3))
FROM ai_message m WHERE m.id=?
""";

    boolean fresh(String id) {
        return Boolean.TRUE.equals(db.queryForObject(FRESH, Boolean.class, id));
    }

    private static ManagementException stale() {
        return new ManagementException(HttpStatus.CONFLICT, "草稿已更新，请重新打开最新卡片。");
    }

    static boolean sensitive(Draft d, List<Map<String, Object>> actions) {
        return d.tool().endsWith("_delete")
                || d.tool().equals("oa_review")
                || d.tool().equals("customer_transfer")
                || d.tool().equals("plan_batch")
                || d.tool().equals("customer_change")
                || d.tool().equals("plan_adjust")
                || d.args().containsKey("_remaining")
                || d.args().getOrDefault("_selected", "").contains(",")
                || d.selection() != null
                        && (d.selection().batched() || d.selection().selected().size() > 1)
                || actions.stream()
                        .anyMatch(a -> a.containsKey("confirm") || "danger".equals(a.get("style")));
    }

    void record(
            String conversation,
            String task,
            String message,
            Reply reply,
            Map<String, Object> body) {
        var d = reply.draft();
        if (d == null
                || !"operation".equals(tools.cardInfo(d).get("intent"))
                || reply.actions().stream().noneMatch(a -> "command".equals(a.get("kind")))) {
            db.update(
                    "DELETE FROM ai_task_draft WHERE task_id=? AND conversation_id=?",
                    task,
                    conversation);
            return;
        }
        boolean confirm = reply.actions().stream().anyMatch(a -> "confirm".equals(a.get("id")));
        String state =
                confirm
                        ? "REVIEW"
                        : d.flow() != null && d.flow().pending()
                                        || d.args().containsKey("_remaining")
                                                && "done".equals(d.args().get("_step"))
                                ? "PAUSED"
                                : "EDITING";
        int seconds = confirm && sensitive(d, reply.actions()) ? 600 : 1800;
        Instant now = Instant.now();
        Instant end = now.plusSeconds(seconds);
        body.put(
                "actions",
                reply.actions().stream()
                        .map(
                                a -> {
                                    var copy = new LinkedHashMap<>(a);
                                    if ("command".equals(copy.get("kind")))
                                        copy.put("expiresAt", end.toString());
                                    return copy;
                                })
                        .toList());
        var life = new LinkedHashMap<String, Object>();
        life.put("status", state);
        life.put("validSeconds", seconds);
        life.put("serverTime", now.toString());
        life.put("expiresAt", end.toString());
        life.put("recoverable", true);
        life.put("recoveryHandle", id());
        life.put("revision", 1);
        body.put("lifecycle", life);
        // Carry partial values only into compatible fresh forms on the same unfinished task.
        var prior =
                db.queryForList(
                        "SELECT d.input_json,m.body_json FROM ai_task_draft d JOIN ai_message m ON"
                                + " m.id=d.message_id WHERE d.task_id=? AND d.conversation_id=? AND"
                                + " d.tool_name=? AND d.input_json IS NOT NULL",
                        task,
                        conversation,
                        d.tool());
        String inputs = null;
        if (!prior.isEmpty() && !confirm) {
            var values = restore(prior.getFirst(), json.valueToTree(body).path("blocks"));
            if (!values.isEmpty()) {
                inputs = json.writeValueAsString(values);
            }
        }
        db.update(
                """
INSERT INTO ai_task_draft(task_id,conversation_id,company_id,user_id,message_id,tool_name,status,draft_json,input_json,confirmation_expires_at)
SELECT ?,id,company_id,user_id,?,?,?,?,?,? FROM ai_conversation WHERE id=?
ON DUPLICATE KEY UPDATE message_id=VALUES(message_id),tool_name=VALUES(tool_name),status=VALUES(status),
  draft_json=VALUES(draft_json),input_json=VALUES(input_json),revision=1,confirmation_expires_at=VALUES(confirmation_expires_at)
""",
                task,
                message,
                d.tool(),
                state,
                json.writeValueAsString(d),
                inputs,
                java.sql.Timestamp.from(end),
                conversation);
    }

    private List<JsonNode> forms(JsonNode blocks) {
        return blocks.valueStream()
                .flatMap(
                        b ->
                                "group".equals(b.path("type").asString())
                                        ? b.path("children").valueStream()
                                        : java.util.stream.Stream.of(b))
                .filter(b -> "form".equals(b.path("type").asString()))
                .toList();
    }

    private Map<String, Map<String, Object>> restore(Map<String, Object> row, JsonNode blocks) {
        var stored = json.readTree(row.get("input_json").toString());
        var before = forms(json.readTree(row.get("body_json").toString()).path("blocks"));
        var current = forms(blocks);
        var out = new LinkedHashMap<String, Map<String, Object>>();
        for (var form : current) {
            String id = form.path("id").asString();
            var prev =
                    before.stream()
                            .filter(b -> id.equals(b.path("id").asString()))
                            .findFirst()
                            .orElse(
                                    before.size() == 1 && current.size() == 1
                                            ? before.getFirst()
                                            : null);
            if (prev == null) continue;
            for (var field : form.path("fields")) {
                String key = field.path("key").asString();
                var value = stored.path(prev.path("id").asString()).path(key);
                if (value.isMissingNode()
                        || field.path("readOnly").asBoolean()
                        || !form.path("values").path(key).equals(prev.path("values").path(key)))
                    continue;
                Object v = json.convertValue(value, Object.class);
                try {
                    validate(field, v);
                } catch (IllegalArgumentException changed) {
                    continue;
                }
                out.computeIfAbsent(id, k -> new LinkedHashMap<>()).put(key, v);
            }
        }
        return out;
    }

    private void validate(JsonNode f, Object value) {
        if (f.path("readOnly").asBoolean()
                || f.path("key").asString().toLowerCase(Locale.ROOT).contains("password"))
            throw new IllegalArgumentException("不可暂存此字段");
        if (value == null || "".equals(value)) return;
        AiInputs.fieldValue(json, f, value);
    }

    long save(ManagementUser u, String conversation, Patch patch) {
        var rows =
                db.queryForList(
                        """
SELECT d.task_id,d.tool_name,d.revision,m.body_json FROM ai_task_draft d JOIN ai_message m ON m.id=d.message_id
JOIN ai_conversation c ON c.id=d.conversation_id AND c.last_message=d.message_id
WHERE d.conversation_id=? AND d.message_id=? AND d.revision=? AND d.status='EDITING'
""",
                        conversation,
                        patch.messageId(),
                        patch.revision());
        if (rows.size() != 1 || patch.values() == null) throw stale();
        var row = rows.getFirst();
        if (!tools.writable(u, row.get("tool_name").toString()))
            throw new ManagementException(HttpStatus.FORBIDDEN, "无权暂存该操作");
        var blocks = forms(json.readTree(row.get("body_json").toString()).path("blocks"));
        patch.values()
                .forEach(
                        (id, fields) -> {
                            if (fields == null) throw stale();
                            var form =
                                    blocks.stream()
                                            .filter(b -> id.equals(b.path("id").asString()))
                                            .findFirst()
                                            .orElseThrow(DraftStore::stale);
                            fields.forEach(
                                    (k, v) ->
                                            validate(
                                                    form.path("fields")
                                                            .valueStream()
                                                            .filter(
                                                                    f ->
                                                                            k.equals(
                                                                                    f.path("key")
                                                                                            .asString()))
                                                            .findFirst()
                                                            .orElseThrow(DraftStore::stale),
                                                    v));
                        });
        var inputs = json.writeValueAsString(patch.values());
        if (inputs.length() > 65536) throw new IllegalArgumentException("暂存内容过长");
        if (db.update(
                        "UPDATE ai_task_draft SET input_json=?,revision=revision+1 WHERE"
                                + " message_id=? AND revision=?",
                        inputs,
                        patch.messageId(),
                        patch.revision())
                != 1) throw stale();
        return patch.revision() + 1;
    }

    void decorate(ManagementUser u, String conversation, List<JsonNode> messages) {
        var records = new HashMap<String, Map<String, Object>>();
        for (var row :
                db.queryForList(
                        """
SELECT d.message_id,d.revision,d.input_json,d.tool_name,d.status,d.confirmation_expires_at,
  (d.confirmation_expires_at<=NOW(3) OR m.created_at<TIMESTAMPADD(SECOND,-COALESCE(CAST(m.body_json->>'$.lifecycle.validSeconds' AS SIGNED),1800),NOW(3))) expired
FROM ai_task_draft d JOIN ai_message m ON d.message_id=m.id WHERE d.conversation_id=?
""",
                        conversation)) records.put(row.get("message_id").toString(), row);
        for (var m : messages) {
            var row = records.get(m.path("id").asString());
            if (row == null) {
                if (m.path("lifecycle") instanceof ObjectNode old) {
                    old.put("recoverable", false);
                    old.remove("values");
                }
                continue;
            }
            ObjectNode life =
                    m.path("lifecycle") instanceof ObjectNode current
                            ? current
                            : ((ObjectNode) m).putObject("lifecycle");
            boolean permitted = tools.writable(u, row.get("tool_name").toString());
            boolean expired =
                    "1".equals(row.get("expired").toString())
                            || Boolean.TRUE.equals(row.get("expired"));
            life.put("serverTime", Instant.now().toString());
            life.put("revision", ((Number) row.get("revision")).longValue());
            life.put("recoverable", permitted);
            if (!life.has("recoveryHandle")) life.put("recoveryHandle", m.path("id").asString());
            life.put(
                    "status",
                    !permitted ? "FORBIDDEN" : expired ? "EXPIRED" : row.get("status").toString());
            if (expired) life.put("reason", "CONFIRMATION_EXPIRED");
            if (permitted && row.get("input_json") != null)
                life.set("values", json.readTree(row.get("input_json").toString()));
            else life.remove("values");
        }
    }
}
