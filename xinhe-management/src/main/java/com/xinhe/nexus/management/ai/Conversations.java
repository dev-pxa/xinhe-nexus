package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.ManagementException;

import org.springframework.ai.chat.messages.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@Service
class Conversations {
    record ReplyTo(String messageId, int revision) {}

    record Send(String clientMessageId, String text, ReplyTo replyTo) {}

    record Submit(
            String clientActionId,
            String messageId,
            int revision,
            String actionId,
            String handle,
            Map<String, Map<String, Object>> inputs) {}

    record Started(
            String runId,
            String taskId,
            String model,
            List<Message> context,
            Draft previousDraft) {}

    /** Live text is disposable; the committed final snapshot is authoritative across replicas. */
    private record Live(
            StringBuffer text,
            java.util.concurrent.atomic.AtomicReference<String> stage,
            Thread worker) {}

    private final java.util.concurrent.ConcurrentMap<String, Live> liveRuns =
            new java.util.concurrent.ConcurrentHashMap<>();

    String partial(String run) {
        var live = liveRuns.get(run);
        return live == null ? "" : live.text().toString();
    }

    String stage(String run) {
        var live = liveRuns.get(run);
        return live == null ? "" : live.stage().get();
    }

    static String outputId(String run) {
        return UUID.nameUUIDFromBytes(("assistant:" + run).getBytes(StandardCharsets.UTF_8))
                .toString();
    }

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final QwenAgent agent;
    private final BusinessTools tools;
    private final ObjectMapper json;

    Conversations(
            JdbcTemplate db,
            TransactionTemplate tx,
            QwenAgent agent,
            BusinessTools tools,
            ObjectMapper json) {
        this.db = db;
        this.tx = tx;
        this.agent = agent;
        this.tools = tools;
        this.json = json;
    }

    private long company(ManagementUser u) {
        return Objects.requireNonNullElse(u.companyId(), 0L);
    }

    private static ManagementException conflict(String message) {
        return new ManagementException(HttpStatus.CONFLICT, message);
    }

    private static ManagementException missing() {
        return new ManagementException(HttpStatus.NOT_FOUND, "找不到这段对话");
    }

    private void check(ManagementUser user) {
        if (user.mustChangePassword())
            throw new ManagementException(HttpStatus.FORBIDDEN, "请先修改初始密码");
    }

    private Map<String, Object> owned(ManagementUser user, String conversation, boolean lock) {
        check(user);
        var rows =
                db.queryForList(
                        "SELECT * FROM ai_conversation WHERE id=? AND user_id=? AND company_id=?"
                                + (lock ? " FOR UPDATE" : ""),
                        conversation,
                        user.id(),
                        company(user));
        if (rows.isEmpty()) throw missing();
        var row = rows.getFirst();
        if (lock
                && row.get("active_run") != null
                && Boolean.TRUE.equals(
                        db.queryForObject(
                                "SELECT active_since<NOW(3)-INTERVAL 4 MINUTE FROM ai_conversation"
                                        + " WHERE id=?",
                                Boolean.class,
                                conversation))) {
            finish(
                    conversation,
                    row.get("active_run").toString(),
                    Reply.say("处理超时，可重新发送。"),
                    "failed");
            row.put("active_run", null);
            row.put(
                    "last_message",
                    db.queryForObject(
                            "SELECT last_message FROM ai_conversation WHERE id=?",
                            String.class,
                            conversation));
        }
        return row;
    }

    List<Map<String, Object>> list(ManagementUser user) {
        check(user);
        return db.queryForList(
                "SELECT id,title,updated_at AS updatedAt, CAST(UNIX_TIMESTAMP(updated_at)*1000 AS"
                        + " UNSIGNED) AS updatedAtMs FROM ai_conversation WHERE user_id=? AND"
                        + " company_id=? ORDER BY updated_at DESC,id DESC",
                user.id(),
                company(user));
    }

    int delete(ManagementUser user, String id) {
        check(user);
        return tx.execute(
                status -> {
                    var rows =
                            db.queryForList(
                                    "SELECT id,active_run FROM ai_conversation WHERE user_id=? AND"
                                            + " company_id=?"
                                            + (id == null ? "" : " AND id=?")
                                            + " ORDER BY id FOR UPDATE",
                                    id == null
                                            ? new Object[] {user.id(), company(user)}
                                            : new Object[] {user.id(), company(user), id});
                    if (id != null && rows.isEmpty()) throw missing();
                    for (var row : rows) {
                        var conversation = row.get("id");
                        db.update("DELETE FROM ai_run WHERE conversation_id=?", conversation);
                        db.update("DELETE FROM ai_message WHERE conversation_id=?", conversation);
                        db.update("DELETE FROM ai_conversation WHERE id=?", conversation);
                    }
                    org.springframework.transaction.support.TransactionSynchronizationManager
                            .registerSynchronization(
                                    new org.springframework.transaction.support
                                            .TransactionSynchronization() {
                                        @Override
                                        public void afterCommit() {
                                            for (var row : rows) {
                                                if (row.get("active_run") instanceof String run) {
                                                    var live = liveRuns.get(run);
                                                    if (live != null) live.worker().interrupt();
                                                }
                                            }
                                        }
                                    });
                    return rows.size();
                });
    }

    Map<String, String> create(ManagementUser user) {
        check(user);
        String id = id();
        db.update(
                "INSERT INTO ai_conversation(id,user_id,company_id,title) VALUES(?,?,?,'新对话')",
                id,
                user.id(),
                company(user));
        return Map.of("id", id);
    }

    Map<String, Object> snapshot(ManagementUser user, String conversation) {
        return tx.execute(
                status -> {
                    var row = owned(user, conversation, true);
                    var result = new LinkedHashMap<String, Object>();
                    result.put(
                            "messages",
                            db.query(
                                    "SELECT body_json FROM ai_message WHERE conversation_id=? ORDER"
                                            + " BY seq",
                                    (rs, i) -> json.readTree(rs.getString(1)),
                                    conversation));
                    result.put("activeRunId", row.get("active_run"));
                    result.put("lastEventId", null);
                    return result;
                });
    }

    private static String hash(String value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void clientId(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{1,80}"))
            throw new IllegalArgumentException("客户端请求编号无效");
    }

    private Map<String, Object> replay(String conversation, String key, String hash) {
        var rows =
                db.queryForList(
                        "SELECT id,request_hash,body_json FROM ai_message WHERE conversation_id=?"
                                + " AND request_id=?",
                        conversation,
                        key);
        if (rows.isEmpty()) return null;
        var row = rows.getFirst();
        if (!hash.equals(row.get("request_hash"))) throw conflict("该请求编号已用于其他内容");
        return row;
    }

    private void save(
            String conversation,
            String messageId,
            String task,
            String run,
            String role,
            Reply reply,
            String key,
            String digest,
            String model) {
        var body = new LinkedHashMap<>(message(messageId, conversation, role, reply));
        body.put("taskId", task);
        if (run != null) body.put("runId", run);
        db.update(
                "INSERT INTO"
                    + " ai_message(id,conversation_id,request_id,request_hash,model_id,role_name,body_json,draft_json)"
                    + " VALUES(?,?,?,?,?,?,?,?)",
                messageId,
                conversation,
                key,
                digest,
                model,
                role,
                json.writeValueAsString(body),
                reply.draft() == null ? null : json.writeValueAsString(reply.draft()));
        db.update(
                "UPDATE ai_conversation SET last_message=?,updated_at=NOW(3) WHERE id=?",
                messageId,
                conversation);
    }

    Reply continueSelection(
            ManagementUser user, String task, String tool, Map<String, String> changes) {
        var drafts =
                db.queryForList(
                        """
SELECT m.draft_json FROM ai_run r JOIN ai_conversation c ON c.active_run=r.id
JOIN ai_message m ON m.conversation_id=c.id AND m.role_name='assistant'
WHERE r.task_id=? AND c.company_id=? AND c.user_id=? AND m.body_json->>'$.taskId'=?
ORDER BY m.seq DESC LIMIT 1
""",
                        String.class,
                        task,
                        user.companyId(),
                        user.id(),
                        task);
        if (drafts.isEmpty() || drafts.getFirst() == null) throw conflict("请选择要办理的记录");
        var d = json.readValue(drafts.getFirst(), Draft.class);
        if (!tool.equals(d.tool()) || d.selection() == null || d.selection().selected().isEmpty())
            throw conflict("请选择要办理的记录");
        return tools.select(user, d, d.selection().selected(), TargetLookup.businessArgs(changes));
    }

    private List<Message> context(String conversation) {
        var rows =
                db.queryForList(
                        "SELECT role_name,body_json,draft_json FROM ai_message WHERE"
                                + " conversation_id=? ORDER BY seq DESC LIMIT 14",
                        conversation);
        var out = new ArrayList<Message>();
        for (var r : rows.reversed()) {
            var blocks = json.readTree(r.get("body_json").toString()).path("blocks");
            if ("user".equals(r.get("role_name")))
                out.add(new UserMessage(blocks.get(0).path("text").asString()));
            else {
                var summary = new ArrayList<String>();
                for (var block : blocks) {
                    switch (block.path("type").asString()) {
                        case "text" -> summary.add(block.path("text").asString());
                        case "status" -> summary.add(block.path("title").asString());
                        case "facts" ->
                                block.path("items")
                                        .forEach(
                                                item ->
                                                        summary.add(
                                                                item.path("label").asString()
                                                                        + "："
                                                                        + item.path("value")
                                                                                .asString()));
                        case "form" -> {
                            for (var field : block.path("fields")) {
                                var options = new ArrayList<String>();
                                for (var choice : field.path("options"))
                                    options.add(choice.path("label").asString());
                                summary.add(
                                        "待补充："
                                                + field.path("label").asString()
                                                + (options.isEmpty()
                                                        ? ""
                                                        : "，可选：" + String.join("、", options)));
                            }
                        }
                        case "records" -> {
                            for (var record : block.path("rows")) {
                                var cells = new ArrayList<String>();
                                for (var col : block.path("columns")) {
                                    var val = record.path("cells").get(col.path("key").asString());
                                    if (val != null)
                                        cells.add(
                                                col.path("label").asString()
                                                        + "："
                                                        + val.asString());
                                }
                                summary.add(String.join("，", cells));
                            }
                        }
                        default -> {}
                    }
                }
                String text = String.join("\n", summary);
                if (text.length() > 7500) text = text.substring(0, 7500);
                var first = blocks.get(0);
                String title =
                        first.path("type").asString().equals("status")
                                ? first.path("title").asString()
                                : "";
                String entity =
                        switch (title) {
                            case "已完成：创建计划项", "已完成：修改计划项", "已完成：设置计划完成状态" -> "plan";
                            case "已完成：新建客户", "已完成：修改客户" -> "customer";
                            case "已完成：新建普通员工账号", "已完成：修改当前公司用户资料" -> "user";
                            default -> "";
                        };
                String recordId = "", period = "";
                if (!entity.isEmpty()) {
                    for (var block : blocks)
                        if ("业务回执".equals(block.path("fallback").asString()))
                            for (var item : block.path("items"))
                                if ("记录编号".equals(item.path("label").asString()))
                                    recordId = item.path("value").asString();
                    for (var action : json.readTree(r.get("body_json").toString()).path("actions"))
                        if ("view".equals(action.path("id").asString()))
                            period =
                                    "weeklyPlan.item".equals(action.path("routeKey").asString())
                                            ? "weekly"
                                            : "daily";
                }
                if (first.has("recordRef")) {
                    var ref = first.path("recordRef");
                    entity = ref.path("entity").asString();
                    recordId = ref.path("recordId").asString();
                    period = ref.path("period").asString();
                }
                out.add(
                        AssistantMessage.builder()
                                .content(text)
                                .properties(
                                        Map.of(
                                                "entity",
                                                entity,
                                                "recordId",
                                                recordId,
                                                "period",
                                                period))
                                .build());
            }
        }
        return out;
    }

    Map<String, String> send(
            ManagementUser user, String conversation, Send send, QwenAgent.Session session) {
        clientId(send.clientMessageId());
        String text = Objects.toString(send.text(), "").strip();
        if (text.isEmpty() || text.length() > 4000)
            throw new IllegalArgumentException("请输入 1 至 4000 字");
        Started start =
                tx.execute(
                        st -> {
                            var row = owned(user, conversation, true);
                            String digest = hash("send:" + text);
                            var old = replay(conversation, send.clientMessageId(), digest);
                            if (old != null) {
                                var body = json.readTree(old.get("body_json").toString());
                                return new Started(
                                        old.get("id").toString(),
                                        body.path("taskId").asString(),
                                        null,
                                        null,
                                        null);
                            }
                            if (row.get("active_run") != null) throw conflict("上一轮仍在处理中");
                            if (send.replyTo() != null
                                    && (!Objects.equals(
                                                    row.get("last_message"),
                                                    send.replyTo().messageId())
                                            || send.replyTo().revision() != 1))
                                throw conflict("对话已有新消息，请核对后重新发送");
                            var history = context(conversation);
                            String model =
                                    db.queryForObject(
                                            "SELECT model_id FROM ai_model_setting WHERE id=1",
                                            String.class);
                            String run = id(), task = id();
                            Map<String, Object> previous =
                                    row.get("last_message") == null
                                            ? null
                                            : db.queryForMap(
                                                    "SELECT body_json,draft_json FROM ai_message"
                                                            + " WHERE id=?",
                                                    row.get("last_message"));
                            if (previous != null && previous.get("draft_json") != null)
                                task =
                                        json.readTree(previous.get("body_json").toString())
                                                .path("taskId")
                                                .asString();
                            save(
                                    conversation,
                                    run,
                                    task,
                                    run,
                                    "user",
                                    Reply.say(text),
                                    send.clientMessageId(),
                                    digest,
                                    model);
                            db.update(
                                    "INSERT INTO"
                                            + " ai_run(id,conversation_id,task_id,model_id,outcome)"
                                            + " VALUES(?,?,?,?,'running')",
                                    run,
                                    conversation,
                                    task,
                                    model);
                            db.update(
                                    "UPDATE ai_conversation SET"
                                        + " title=IF(title='新对话',?,title),active_run=?,active_since=NOW(3)"
                                        + " WHERE id=?",
                                    text.codePoints()
                                            .limit(32)
                                            .collect(
                                                    StringBuilder::new,
                                                    StringBuilder::appendCodePoint,
                                                    StringBuilder::append)
                                            .toString(),
                                    run,
                                    conversation);
                            // Only an explicit confirmation of the immediately preceding preview
                            // may commit without a button.
                            String confirmation = TurnIntent.confirmation(text);
                            if (previous != null
                                    && previous.get("draft_json") != null
                                    && confirmation != null) {
                                if (send.replyTo() == null) throw conflict("请先打开最新的操作卡片");
                                String action = confirmation.equals("取消") ? "cancel" : "confirm";
                                var message = json.readTree(previous.get("body_json").toString());
                                for (var offered : message.path("actions"))
                                    if (action.equals(offered.path("id").asString())) {
                                        boolean fresh =
                                                db.queryForObject(
                                                        "SELECT created_at>=NOW(3)-INTERVAL 30"
                                                            + " MINUTE FROM ai_message WHERE id=?",
                                                        Boolean.class,
                                                        message.path("id").asString());
                                        if (!fresh) throw conflict("操作已过期，请重新生成预览");
                                        var draft =
                                                json.readValue(
                                                        previous.get("draft_json").toString(),
                                                        Draft.class);
                                        boolean matches =
                                                confirmation.equals("取消")
                                                        || confirmation.equals("确认")
                                                        || confirmation.equals("确认提交")
                                                        || confirmation.equals("确认创建")
                                                                && draft.tool().endsWith("_create")
                                                        || confirmation.equals("确认删除")
                                                                && draft.tool().endsWith("_delete");
                                        if (!matches
                                                || draft.tool().endsWith("_delete")
                                                        && !action.equals("cancel")) {
                                            finish(
                                                    conversation,
                                                    run,
                                                    tools.repeatPreview(user, draft),
                                                    "waiting");
                                        } else {
                                            Reply next =
                                                    action.equals("cancel")
                                                            ? Reply.say("已取消本次操作。")
                                                            : tools.commit(user, draft);
                                            finish(
                                                    conversation,
                                                    run,
                                                    next,
                                                    next.draft() == null ? "completed" : "waiting");
                                        }
                                        return new Started(run, task, model, null, null);
                                    }
                            }
                            Draft prior =
                                    previous != null && previous.get("draft_json") != null
                                            ? json.readValue(
                                                    previous.get("draft_json").toString(),
                                                    Draft.class)
                                            : null;
                            if (prior != null
                                    && prior.selection() != null
                                    && confirmation == null) {
                                Reply response = tools.selectionText(user, prior, text);
                                if (response != null) {
                                    if (!db.queryForObject(
                                            "SELECT created_at>=NOW(3)-INTERVAL 30 MINUTE FROM"
                                                    + " ai_message WHERE id=?",
                                            Boolean.class,
                                            row.get("last_message")))
                                        response = tools.resume(user, prior);
                                    finish(
                                            conversation,
                                            run,
                                            response,
                                            response.draft() == null ? "completed" : "waiting");
                                    return new Started(run, task, model, null, null);
                                }
                            }
                            history.add(new UserMessage(text));
                            return new Started(run, task, model, history, prior);
                        });
        if (start.context() != null)
            Thread.startVirtualThread(
                    () -> {
                        var live =
                                new Live(
                                        new StringBuffer(),
                                        new java.util.concurrent.atomic.AtomicReference<>(
                                                "正在理解请求…"),
                                        Thread.currentThread());
                        liveRuns.put(start.runId(), live);
                        try {
                            if (!Boolean.TRUE.equals(
                                    db.queryForObject(
                                            "SELECT EXISTS(SELECT 1 FROM ai_conversation WHERE id=?"
                                                    + " AND active_run=?)",
                                            Boolean.class,
                                            conversation,
                                            start.runId()))) return;
                            Reply reply;
                            String outcome;
                            try {
                                reply =
                                        agent.run(
                                                start.model(),
                                                session,
                                                start.taskId(),
                                                start.context(),
                                                start.previousDraft(),
                                                live.text()::append,
                                                live.stage()::set);
                                outcome = reply.draft() == null ? "completed" : "waiting";
                            } catch (Exception e) {
                                reply =
                                        Reply.say(
                                                e instanceof ManagementException
                                                        ? e.getMessage()
                                                        : "助手暂时不可用，请稍后重试");
                                outcome = "failed";
                            }
                            var result = reply;
                            var end = outcome;
                            tx.executeWithoutResult(
                                    st -> {
                                        var active =
                                                db.queryForList(
                                                        "SELECT active_run FROM ai_conversation"
                                                                + " WHERE id=? FOR UPDATE",
                                                        String.class,
                                                        conversation);
                                        if (active.isEmpty()
                                                || !start.runId().equals(active.getFirst())) return;
                                        if (start.previousDraft() != null
                                                && (result.draft() == null
                                                        || !start.previousDraft()
                                                                .tool()
                                                                .equals(result.draft().tool()))) {
                                            String task = id();
                                            db.update(
                                                    "UPDATE ai_run SET task_id=? WHERE id=?",
                                                    task,
                                                    start.runId());
                                            db.update(
                                                    "UPDATE ai_message SET"
                                                        + " body_json=JSON_SET(body_json,'$.taskId',?)"
                                                        + " WHERE id=?",
                                                    task,
                                                    start.runId());
                                        }
                                        finish(conversation, start.runId(), result, end);
                                    });
                        } finally {
                            liveRuns.remove(start.runId(), live);
                        }
                    });
        return Map.of("runId", start.runId(), "taskId", start.taskId());
    }

    private void finish(String conversation, String run, Reply reply, String outcome) {
        var r =
                db.queryForMap(
                        "SELECT task_id,model_id FROM ai_run WHERE id=? AND conversation_id=?",
                        run,
                        conversation);
        String output = outputId(run);
        save(
                conversation,
                output,
                (String) r.get("task_id"),
                run,
                "assistant",
                reply,
                null,
                null,
                (String) r.get("model_id"));
        db.update("UPDATE ai_run SET outcome=?,output_id=? WHERE id=?", outcome, output, run);
        db.update(
                "UPDATE ai_conversation SET active_run=NULL,active_since=NULL WHERE id=?",
                conversation);
    }

    JsonNode action(ManagementUser user, String task, Submit input) {
        clientId(input.clientActionId());
        if (input.handle() == null || input.actionId() == null || input.messageId() == null)
            throw new IllegalArgumentException("操作凭证不完整");
        return tx.execute(
                st -> {
                    var rows =
                            db.queryForList(
                                    "SELECT m.conversation_id FROM ai_message m JOIN"
                                            + " ai_conversation c ON c.id=m.conversation_id WHERE"
                                            + " m.id=? AND c.user_id=? AND c.company_id=?",
                                    input.messageId(),
                                    user.id(),
                                    company(user));
                    if (rows.isEmpty()) throw missing();
                    String conv = (String) rows.getFirst().get("conversation_id");
                    var row = owned(user, conv, true);
                    var ordered = new TreeMap<String, Map<String, Object>>();
                    if (input.inputs() != null)
                        input.inputs()
                                .forEach(
                                        (k, v) -> {
                                            if (v == null)
                                                throw new IllegalArgumentException("表单输入无效");
                                            ordered.put(k, new TreeMap<>(v));
                                        });
                    String digest =
                            hash(
                                    json.writeValueAsString(
                                            List.of(
                                                    task,
                                                    input.messageId(),
                                                    input.revision(),
                                                    input.actionId(),
                                                    input.handle(),
                                                    ordered)));
                    var old = replay(conv, input.clientActionId(), digest);
                    if (old != null) return json.readTree(old.get("body_json").toString());
                    boolean resume = "resume".equals(input.actionId());
                    if (row.get("active_run") != null) throw conflict("上一轮仍在处理中");
                    if (resume) {
                        var latest =
                                db.queryForList(
                                        "SELECT id FROM ai_message WHERE conversation_id=? AND"
                                            + " role_name='assistant' AND body_json->>'$.taskId'=?"
                                            + " ORDER BY seq DESC LIMIT 1",
                                        String.class,
                                        conv,
                                        task);
                        if (!latest.contains(input.messageId()))
                            throw conflict("该草稿已更新，请使用最新的操作卡片");
                    } else if (!input.messageId().equals(row.get("last_message")))
                        throw conflict("请使用最新的操作卡片");
                    var m =
                            db.queryForMap(
                                    "SELECT body_json,draft_json FROM ai_message WHERE id=?",
                                    input.messageId());
                    var body = json.readTree(m.get("body_json").toString());
                    if (!task.equals(body.path("taskId").asString())
                            || input.revision() != body.path("revision").asInt()
                            || m.get("draft_json") == null) throw conflict("操作已变化");
                    if (!resume
                            && !db.queryForObject(
                                    "SELECT created_at>=NOW(3)-INTERVAL 30 MINUTE FROM ai_message"
                                            + " WHERE id=?",
                                    Boolean.class,
                                    input.messageId())) throw conflict("操作已过期，请重新生成");
                    var offered =
                            body.path("actions")
                                    .valueStream()
                                    .filter(
                                            a ->
                                                    a.path("id").asString().equals(input.actionId())
                                                            && "command"
                                                                    .equals(
                                                                            a.path("kind")
                                                                                    .asString())
                                                            && a.path("handle")
                                                                    .asString()
                                                                    .equals(input.handle()))
                                    .findFirst()
                                    .orElseThrow(() -> conflict("操作凭证无效"));
                    Draft draft = json.readValue(m.get("draft_json").toString(), Draft.class);
                    var args = new LinkedHashMap<>(draft.args());
                    args.putAll(
                            AiInputs.read(
                                    json,
                                    body.path("blocks"),
                                    offered.path("formIds"),
                                    input.inputs()));
                    Reply reply =
                            switch (input.actionId()) {
                                case "cancel" -> Reply.say("已取消本次操作。");
                                case "confirm" -> tools.commit(user, draft);
                                case "currentDate" -> tools.useCurrentDate(user, draft);
                                case "resolve" ->
                                        tools.resolveCustomer(
                                                user, draft, args.get("customerChoice"));
                                case "chooseTargets" -> {
                                    String choice = args.get("targets");
                                    var ids =
                                            choice.startsWith("[")
                                                    ? json.readTree(choice)
                                                            .valueStream()
                                                            .map(v -> v.asString())
                                                            .toList()
                                                    : List.of(choice);
                                    yield tools.select(user, draft, ids, Map.of());
                                }
                                case "resume" -> tools.resume(user, draft);
                                case "fill", "more" ->
                                        draft.selection() == null
                                                ? tools.prepare(user, draft.tool(), args)
                                                : tools.select(
                                                        user,
                                                        draft,
                                                        draft.selection().selected(),
                                                        args);
                                default -> throw conflict("未知操作");
                            };
                    String output = id();
                    save(
                            conv,
                            output,
                            task,
                            null,
                            "assistant",
                            reply,
                            input.clientActionId(),
                            digest,
                            null);
                    return json.readTree(
                            db.queryForObject(
                                    "SELECT body_json FROM ai_message WHERE id=?",
                                    String.class,
                                    output));
                });
    }

    Map<String, Object> run(ManagementUser u, String id, boolean stop) {
        check(u);
        if (!stop) {
            var rows =
                    db.queryForList(
                            """
SELECT r.outcome,r.conversation_id AS conversationId,r.task_id AS taskId,m.body_json AS message,
       CASE WHEN r.outcome='running' AND c.active_since<NOW(3)-INTERVAL 4 MINUTE THEN 1 ELSE 0 END AS expired
FROM ai_run r JOIN ai_conversation c ON c.id=r.conversation_id LEFT JOIN ai_message m ON m.id=r.output_id
WHERE r.id=? AND c.user_id=? AND c.company_id=?
""",
                            id,
                            u.id(),
                            company(u));
            if (rows.isEmpty()) throw missing();
            var result = rows.getFirst();
            if (((Number) result.remove("expired")).intValue() == 0) {
                if (result.get("message") != null)
                    result.put("message", json.readTree(result.get("message").toString()));
                return result;
            }
        }
        return tx.execute(
                st -> {
                    var refs =
                            db.queryForList(
                                    "SELECT r.conversation_id FROM ai_run r JOIN ai_conversation c"
                                        + " ON c.id=r.conversation_id WHERE r.id=? AND c.user_id=?"
                                        + " AND c.company_id=?",
                                    id,
                                    u.id(),
                                    company(u));
                    if (refs.isEmpty()) throw missing();
                    String conversation = (String) refs.getFirst().get("conversation_id");
                    var row = owned(u, conversation, true);
                    if (stop && id.equals(row.get("active_run"))) {
                        finish(conversation, id, Reply.say("已停止本轮处理。"), "stopped");
                        var live = liveRuns.get(id);
                        if (live != null) live.worker().interrupt();
                    }
                    var result =
                            db.queryForMap(
                                    "SELECT r.outcome,r.conversation_id AS conversationId,r.task_id"
                                            + " AS taskId,m.body_json AS message FROM ai_run r LEFT"
                                            + " JOIN ai_message m ON m.id=r.output_id WHERE r.id=?",
                                    id);
                    if (result.get("message") != null)
                        result.put("message", json.readTree(result.get("message").toString()));
                    return result;
                });
    }
}
