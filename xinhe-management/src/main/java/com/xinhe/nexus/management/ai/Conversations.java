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
            ModelProfiles.Resolved selected,
            List<Message> context,
            Draft previousDraft) {}

    /** Live text is disposable; the committed final snapshot is authoritative across replicas. */
    private record Live(
            StringBuffer text,
            java.util.concurrent.atomic.AtomicReference<Progress> stage,
            Thread worker) {}

    private final java.util.concurrent.ConcurrentMap<String, Live> liveRuns =
            new java.util.concurrent.ConcurrentHashMap<>();

    String partial(String run) {
        var live = liveRuns.get(run);
        return live == null ? "" : live.text().toString();
    }

    Progress stage(String run) {
        var live = liveRuns.get(run);
        return live == null ? null : live.stage().get();
    }

    static String outputId(String run) {
        return UUID.nameUUIDFromBytes(("assistant:" + run).getBytes(StandardCharsets.UTF_8))
                .toString();
    }

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final QwenAgent agent;
    private final ModelProfiles profiles;
    private final BusinessTools tools;
    private final ObjectMapper json;
    private final DraftStore drafts;

    Conversations(
            JdbcTemplate db,
            TransactionTemplate tx,
            QwenAgent agent,
            ModelProfiles profiles,
            BusinessTools tools,
            ObjectMapper json) {
        this.db = db;
        this.tx = tx;
        this.agent = agent;
        this.profiles = profiles;
        this.tools = tools;
        this.json = json;
        this.drafts = new DraftStore(db, json, tools);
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

    Map<String, Long> autosave(ManagementUser u, String conversation, DraftStore.Patch patch) {
        return tx.execute(
                st -> {
                    var owner = owned(u, conversation, true);
                    if (owner.get("active_run") != null) throw conflict("正在处理上一轮对话");
                    return Map.of("revision", drafts.save(u, conversation, patch));
                });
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
                    // Keep immutable snapshots for retry/idempotency while returning the last
                    // version of each card.
                    @SuppressWarnings("unchecked")
                    var history = (List<JsonNode>) result.get("messages");
                    drafts.decorate(user, conversation, history);
                    var replaced = new HashSet<String>();
                    for (var m : history)
                        if (m.has("replaces")) replaced.add(m.path("replaces").asString());
                    result.put(
                            "messages",
                            history.stream()
                                    .filter(m -> !replaced.contains(m.path("id").asString()))
                                    .toList());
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
        // Carry deferred work only across revisions of this exact task.
        if ("assistant".equals(role)
                && reply.draft() != null
                && reply.draft().flow() == null
                && Set.of(
                                "customer_create",
                                "customer_change",
                                "plan_create",
                                "oa_leave",
                                "oa_review")
                        .contains(reply.draft().tool())) {
            var previous =
                    db.queryForList(
                            """
SELECT draft_json FROM ai_message WHERE conversation_id=?
AND role_name='assistant' AND body_json->>'$.taskId'=? ORDER BY seq DESC LIMIT 1
""",
                            String.class,
                            conversation,
                            task);
            if (!previous.isEmpty() && previous.getFirst() != null) {
                var prior = json.readValue(previous.getFirst(), Draft.class);
                if (prior.flow() != null) reply = prior.flow().wrap(reply);
                else if (reply.draft().tool().equals("customer_create")
                        && reply.draft().nextPlan() == null)
                    reply = CustomerDialogue.attach(reply, prior.nextPlan());
            }
        }
        var body = new LinkedHashMap<>(message(messageId, conversation, role, reply));
        body.put("taskId", task);
        if (reply.draft() != null) body.put("card", tools.cardInfo(reply.draft()));
        if (run != null) body.put("runId", run);
        if ("assistant".equals(role)) drafts.record(conversation, task, messageId, reply, body);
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

    private record Pending(String task, Draft draft) {}

    // owned(...) has already locked the conversation. Only the newest snapshot for
    // each task can be reopened. A receipt or a cancellation closes the entire task.
    private List<Pending> pending(
            ManagementUser user,
            String conversation,
            String domain,
            String hint,
            CustomerDialogue.IndexedUpdate indexed) {
        String requestedTask = null;
        if (indexed != null) {
            // Closed or expired tasks still occupy their original slot. Never renumber
            // remaining customers after cancellation.
            var ids =
                    db.queryForList(
                            """
  SELECT body_json->>'$.taskId' task FROM ai_message
  WHERE conversation_id=? AND role_name='assistant' AND draft_json->>'$.tool'='customer_create'
  GROUP BY task ORDER BY MIN(seq) LIMIT 1 OFFSET ?
""",
                            String.class,
                            conversation,
                            indexed.order() - 1);
            if (ids.isEmpty()) return List.of();
            requestedTask = ids.getFirst();
        }
        var rows =
                db.queryForList(
                        """
SELECT task_id task,draft_json FROM ai_task_draft WHERE conversation_id=? ORDER BY updated_at DESC
""",
                        conversation);
        var matches = new ArrayList<Pending>();
        for (var row : rows) {
            var draft = json.readValue(row.get("draft_json").toString(), Draft.class);
            if (!(draft.tool().startsWith(domain)
                            || ("user_".equals(domain) && StaffCards.supports(draft.tool())))
                    || !tools.writable(user, draft.tool())) continue;
            var candidate = new Pending(row.get("task").toString(), draft);
            if (indexed != null) {
                if (!candidate.task().equals(requestedTask)
                        || !draft.tool().equals("customer_create")) continue;
                var fields = new LinkedHashMap<>(draft.args());
                fields.putAll(indexed.values());
                return List.of(
                        new Pending(
                                requestedTask,
                                new Draft(draft.tool(), fields, null, draft.day())
                                        .withPlan(draft.nextPlan())
                                        .withFlow(draft.flow())));
            }
            if (hint == null
                    || (draft.tool().endsWith("_create") || draft.tool().equals("user_invite"))
                            && draft.args().getOrDefault("name", "").contains(hint))
                matches.add(candidate);
        }
        return matches;
    }

    private Reply previousFavorite(ManagementUser user, String conversation) {
        var rows = db.queryForList("""
                SELECT body_json->>'$.blocks[0].recordRef.recordId'
                FROM ai_message WHERE conversation_id=? AND role_name='assistant'
                AND created_at>=NOW(3)-INTERVAL 30 MINUTE
                AND body_json->>'$.blocks[0].recordRef.entity'='customer'
                ORDER BY seq DESC LIMIT 12
                """, String.class, conversation);
        var refs = new LinkedHashSet<String>();
        for (var ref : rows) {
            if (ref == null || !ref.matches("[1-9][0-9]*")) break;
            refs.add(ref);
            if (refs.size() == 2) return tools.favoriteReference(user, ref, true);
        }
        return Reply.say("请提供要查询收藏状态的客户名称。");
    }

    private Reply chooseDraft(List<Pending> matches) {
        var actions = new ArrayList<Map<String, Object>>();
        var lines = new ArrayList<String>();
        for (var next : matches.stream().limit(8).toList()) {
            var d = next.draft();
            var name = d.args().getOrDefault("name", "");
            String title = tools.cardInfo(d).get("title").toString();
            String label = title + (name.isBlank() ? "" : " · " + TurnContext.mask(name));
            if ((d.tool().endsWith("_create") || d.tool().equals("user_invite"))
                    && name.matches("[一-龥a-zA-Z]{2,32}")
                    && matches.stream()
                                    .filter(
                                            m ->
                                                    m.draft()
                                                            .args()
                                                            .getOrDefault("name", "")
                                                            .contains(name))
                                    .count()
                            == 1)
                actions.add(compose("restore" + actions.size(), label, "切回" + name + "的草稿"));
            else lines.add(label);
        }
        var blocks = new ArrayList<Map<String, Object>>();
        blocks.add(text("有多份未提交的草稿，请选择要继续的事项，或在原卡片上点击“继续这份草稿”。"));
        if (!lines.isEmpty()) blocks.add(text(String.join("、", lines)));
        if (!actions.isEmpty()) blocks.add(buttons(actions));
        return new Reply(blocks, actions, null);
    }

    private List<Message> context(String conversation) {
        var rows =
                db.queryForList(
                        "SELECT role_name,body_json,draft_json FROM ai_message WHERE"
                                + " conversation_id=? ORDER BY seq DESC LIMIT 14",
                        conversation);
        var out = new ArrayList<Message>();
        // Exclude the whole cancelled task, including the original user request.
        // Otherwise the model can recreate a closed draft from the visible transcript.
        var closed = new HashSet<String>();
        for (var r : rows) {
            if (!"assistant".equals(r.get("role_name"))) continue;
            var body = json.readTree(r.get("body_json").toString());
            if (CANCELLED.equals(body.path("blocks").path(0).path("text").asString("")))
                closed.add(body.path("taskId").asString());
        }
        for (var r : rows.reversed()) {
            var body = json.readTree(r.get("body_json").toString());
            if (closed.contains(body.path("taskId").asString())) continue;
            var blocks = body.path("blocks");
            if ("user".equals(r.get("role_name")))
                out.add(new UserMessage(TurnContext.mask(blocks.get(0).path("text").asString())));
            else {
                var summary = new ArrayList<String>();
                for (var block : blocks) {
                    switch (block.path("type").asString()) {
                        case "heading" ->
                                summary.add(
                                        block.path("title").asString()
                                                + " "
                                                + block.path("subtitle").asString(""));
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
                                if (record.has("title")) cells.add(record.path("title").asString());
                                if (record.has("description"))
                                    cells.add(record.path("description").asString());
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
                if (r.get("draft_json") != null) {
                    var state = json.readValue(r.get("draft_json").toString(), Draft.class);
                    summary.addFirst(TurnContext.describe(state));
                }
                String text = TurnContext.mask(String.join("\n", summary));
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
                                                "visibleIds",
                                                first.path("recordRef")
                                                                .path("list")
                                                                .asBoolean(false)
                                                        ? first.path("rows")
                                                                .valueStream()
                                                                .map(
                                                                        item ->
                                                                                item.path("id")
                                                                                        .asString(
                                                                                                ""))
                                                                .toList()
                                                        : List.of(),
                                                "recordName",
                                                first.path("recordRef").path("name").asString(""),
                                                "period",
                                                period))
                                .build());
            }
        }
        return TurnContext.bounded(out);
    }

    Map<String, String> send(
            ManagementUser user, String conversation, Send send, QwenAgent.Session session) {
        clientId(send.clientMessageId());
        String text = Objects.toString(send.text(), "").strip();
        if (text.isEmpty() || text.length() > 4000)
            throw new IllegalArgumentException("请输入 1 至 4000 字");
        TurnContext.checkMessage(text);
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
                                            || !Objects.equals(
                                                    send.replyTo().revision(),
                                                    db.queryForObject(
                                                            "SELECT body_json->>'$.revision' FROM"
                                                                    + " ai_message WHERE id=?",
                                                            Integer.class,
                                                            row.get("last_message")))))
                                throw conflict("对话已有新消息，请核对后重新发送");
                            var history = context(conversation);
                            var selected = profiles.resolve(null);
                            String model = selected.profile().modelName();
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
                            Draft prior =
                                    previous != null && previous.get("draft_json") != null
                                            ? json.readValue(
                                                    previous.get("draft_json").toString(),
                                                    Draft.class)
                                            : null;
                            if (prior == null
                                    && previous != null
                                    && "failed"
                                            .equals(
                                                    json.readTree(
                                                                    previous.get("body_json")
                                                                            .toString())
                                                            .path("outcome")
                                                            .asString(""))) {
                                var last =
                                        db.queryForList(
                                                "SELECT draft_json FROM ai_message WHERE"
                                                    + " conversation_id=? AND role_name='assistant'"
                                                    + " AND id<>? AND created_at>=NOW(3)-INTERVAL"
                                                    + " 30 MINUTE ORDER BY seq DESC LIMIT 1",
                                                String.class,
                                                conversation,
                                                row.get("last_message"));
                                if (!last.isEmpty() && last.getFirst() != null) {
                                    var query = json.readValue(last.getFirst(), Draft.class);
                                    if (!tools.writable(user, query.tool())) prior = query;
                                }
                            }
                            String hint = TurnContext.namedDraft(text);
                            String resume = hint == null ? TurnContext.resumeDomain(text) : "";
                            boolean nextStep =
                                    text.matches(
                                            "(?:那|好[，,"
                                                + " ]*)?(?:开始办理|继续办理|接着办|继续|下一步|继续下一步|接着来|重试这一步|继续刚才的任务)[吧。！!]*");
                            if (nextStep
                                    && (prior == null
                                            || prior.flow() != null
                                            || prior.args().containsKey("_remaining")
                                            || prior.selection() != null
                                                    && prior.selection().batched()
                                            || !tools.writable(user, prior.tool()))) resume = "";
                            boolean checkDraft =
                                    text.matches("(?:刚才|刚刚|之前)(?:的)?那(?:个|条|份)(?:草稿)?还在吗[？?。]*");
                            if (checkDraft) resume = "";
                            var indexed =
                                    prior != null && prior.tool().equals("customer_create")
                                            ? CustomerDialogue.indexed(text)
                                            : null;
                            if (indexed != null) resume = "customer_create";
                            boolean pause = TurnContext.pause(text);
                            List<Pending> resumable =
                                    resume == null
                                            ? List.of()
                                            : pending(user, conversation, resume, hint, indexed);
                            if (nextStep
                                    && resume != null
                                    && prior != null
                                    && tools.writable(user, prior.tool())) {
                                String currentTask = task;
                                resumable =
                                        resumable.stream()
                                                .filter(p -> currentTask.equals(p.task()))
                                                .toList();
                            }
                            Pending pending = resumable.size() == 1 ? resumable.getFirst() : null;
                            String second = CustomerDialogue.second(prior, text);
                            var revision =
                                    prior != null && prior.flow() != null
                                            ? prior.flow().revise(text, tools.today())
                                            : null;
                            var changes = PlanDraftChanges.revise(prior, text, java.time.LocalDate.parse(tools.today()));
                            Reply visit = revision == null && changes == null
                                    ? DialogueRules.start(tools, user, text, prior) : null;
                            if (visit == null && text.matches("(?:前面|前一|上一|之前)(?:那|一)?家(?:客户)?我?(?:收藏过没有|收藏过吗|收藏了吗|是否收藏)[。？?]*"))
                                visit = previousFavorite(user, conversation);
                            if (visit == null && previous != null) {
                                var ref = json.readTree(previous.get("body_json").toString())
                                        .path("blocks").path(0).path("recordRef");
                                String customer = ref.path("recordId").asString("");
                                if ("customer".equals(ref.path("entity").asString(""))
                                        && customer.matches("[1-9][0-9]*")
                                        && drafts.fresh(row.get("last_message").toString())) {
                                    if (text.matches("(?:请|帮我)?把(?:这家|它|这个客户|这家客户)收藏(?:一下|起来)?[吧。！!]*"))
                                        visit = tools.favoriteReference(user,customer,false);
                                    else if (text.matches("(?:这家|这个客户|这家客户)(?:现在)?(?:是)?谁(?:在)?负责(?:的)?[。？?]*"))
                                        visit = tools.prepare(user,"customer_detail",Map.of("id",customer));
                                }
                            }
                            boolean planning = visit == null && changes == null && revision == null && CompositePlanner.matches(text);
                            if (planning && TaskPlanner.separateDays(text)) {
                                visit = TaskPlanner.tryStart(tools, user, text, prior);
                                if (visit != null) planning = false;
                            }
                            if (visit == null && !planning && changes == null)
                                visit = TaskPlanner.tryStart(tools, user, text, prior);
                            if (visit == null && !planning)
                                visit =
                                        CustomerDialogue.visit(
                                                tools,
                                                user,
                                                text,
                                                java.time.LocalDate.now(
                                                        java.time.ZoneId.of("Asia/Shanghai")));
                            if (visit == null
                                    && text.matches(
                                            "(?:先等等[，, ]*|等一下[，,"
                                                + " ]*|先)?(?:帮我)?(?:看看|查一下|看一下)明天(?:下午|上午)?(?:有没有|有啥|还有什么|有什么)(?:别的|其他)?(?:安排|计划)[。？?]*")) {
                                visit =
                                        tools.prepare(
                                                user,
                                                "plan_list",
                                                Map.of(
                                                        "period",
                                                        "daily",
                                                        "day",
                                                        java.time.LocalDate.parse(tools.today())
                                                                .plusDays(1)
                                                                .toString()));
                            }
                            if (revision == null && (planning || second != null || visit != null))
                                task = id();
                            if (pause || resume != null)
                                task = pending == null || checkDraft ? id() : pending.task();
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
                            if (revision != null) {
                                finish(
                                        conversation,
                                        run,
                                        revision,
                                        waiting(revision) ? "waiting" : "completed");
                                return new Started(run, task, selected, null, null);
                            }
                            var unsupported = OaLanguage.unsupported(text);
                            if (unsupported != null) {
                                finish(conversation, run, Reply.say(unsupported), "completed");
                                return new Started(run, task, selected, null, null);
                            }
                            if (pause || resume != null) {
                                Reply reply;
                                if (pause)
                                    reply =
                                            Reply.say(
                                                    prior != null
                                                                    && tools.writable(
                                                                            user, prior.tool())
                                                            ? "已暂停，尚未提交。30 分钟内可以说“继续刚才的草稿”。"
                                                            : "当前没有正在办理的草稿。");
                                else if (resumable.size() > 1) reply = chooseDraft(resumable);
                                else if (pending == null)
                                    reply =
                                            Reply.say(
                                                    hint != null
                                                            ? "没有找到唯一匹配的草稿，请提供更完整的名称。"
                                                            : "当前会话没有可继续的草稿，请重新说明要办理的事项。");
                                else if (checkDraft)
                                    reply = Reply.say("当前会话还有未提交的草稿，可以说“继续刚才的草稿”。");
                                else reply = tools.resume(user, pending.draft());
                                finish(
                                        conversation,
                                        run,
                                        reply,
                                        reply.draft() == null ? "completed" : "waiting");
                                return new Started(run, task, selected, null, null);
                            }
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
                                        boolean fresh = drafts.fresh(message.path("id").asString());
                                        if (!fresh && !"cancel".equals(action))
                                            throw conflict("操作已过期，请重新核对");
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
                                                || action.equals("confirm")
                                                        && offered.has("confirm")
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
                                                            ? cancel(draft)
                                                            : tools.commit(user, draft);
                                            finish(
                                                    conversation,
                                                    run,
                                                    next,
                                                    next.draft() == null ? "completed" : "waiting");
                                        }
                                        return new Started(run, task, selected, null, null);
                                    }
                            }
                            if (confirmation != null) {
                                // A premature "confirm" must not consume a partly filled task.
                                Reply again =
                                        confirmation.equals("取消")
                                                ? Reply.say(CANCELLED)
                                                : prior != null
                                                                && tools.writable(
                                                                        user, prior.tool())
                                                        ? tools.resume(user, prior)
                                                        : Reply.say("当前没有可直接确认或取消的操作。请先打开要办理的草稿。");
                                finish(
                                        conversation,
                                        run,
                                        again,
                                        waiting(again) ? "waiting" : "completed");
                                return new Started(run, task, selected, null, null);
                            }
                            if (planning) {
                                history.add(new UserMessage(text));
                                return new Started(run, task, selected, history, null);
                            }
                            if (second != null || visit != null) {
                                var next =
                                        visit != null
                                                ? visit
                                                : tools.prepare(
                                                        user,
                                                        "customer_create",
                                                        Map.of("name", second));
                                finish(
                                        conversation,
                                        run,
                                        next,
                                        waiting(next) ? "waiting" : "completed");
                                return new Started(run, task, selected, null, null);
                            }
                            if (previous != null) {
                                if (prior != null
                                        && "customer_filter".equals(prior.tool())
                                        && "true".equals(prior.args().get("favorite"))
                                        && text.matches(
                                                "^(?:这家|那家|这个客户|这家客户)[^，,。]{0,12}[，,"
                                                    + " ]*(?:帮我)?(?:把星去掉|取消收藏|移出收藏)[吧了。！!]*$")) {
                                    var visible = BatchCards.split(prior.args().get("_shown"));
                                    var favorite =
                                            db.queryForList(
                                                    """
SELECT body_json->>'$.blocks[0].favoriteRef' FROM ai_message
WHERE conversation_id=? AND role_name='assistant' AND body_json->>'$.blocks[0].tone'='success'
AND created_at>=NOW(3)-INTERVAL 30 MINUTE ORDER BY seq DESC LIMIT 1
""",
                                                    String.class,
                                                    conversation);
                                    var ref =
                                            visible.size() == 1
                                                    ? visible.getFirst()
                                                    : favorite.isEmpty()
                                                            ? null
                                                            : favorite.getFirst();
                                    var response =
                                            ref != null && visible.contains(ref)
                                                    ? tools.cardAction(
                                                            user,
                                                            new Draft(
                                                                    "customer_unfavorite",
                                                                    Map.of("ref", ref),
                                                                    null,
                                                                    prior.day()),
                                                            "open",
                                                            new AiInputs.Forms(Map.of()))
                                                    : tools.prepare(
                                                            user, "customer_unfavorite", Map.of());
                                    var nextTask = id();
                                    db.update(
                                            "UPDATE ai_run SET task_id=? WHERE id=?",
                                            nextTask,
                                            run);
                                    finish(
                                            conversation,
                                            run,
                                            response,
                                            waiting(response) ? "waiting" : "completed");
                                    return new Started(run, nextTask, selected, null, null);
                                }
                                var reference = changes != null ? null :
                                        recentPlan(
                                                user,
                                                conversation,
                                                json.readTree(previous.get("body_json").toString()),
                                                text);
                                if (reference != null) {
                                    finish(
                                            conversation,
                                            run,
                                            reference,
                                            waiting(reference) ? "waiting" : "completed");
                                    return new Started(run, task, selected, null, null);
                                }
                            }
                            if (previous != null
                                    && text.matches(
                                            ".*(?:这家|那家|这个客户|这位客户).*(?:谁负责|我负责|负责人是谁|还是我).*")
                                    && !text.matches(".*(改|转|换|交给).*")) {
                                var recent =
                                        db.queryForList(
                                                """
SELECT draft_json FROM ai_message WHERE conversation_id=? AND role_name='assistant'
AND body_json->>'$.taskId'=? AND draft_json->>'$.tool'='customer_transfer'
AND created_at>=NOW(3)-INTERVAL 30 MINUTE ORDER BY seq DESC LIMIT 1
""",
                                                String.class,
                                                conversation,
                                                json.readTree(previous.get("body_json").toString())
                                                        .path("taskId")
                                                        .asString());
                                if (!recent.isEmpty()) {
                                    var read =
                                            tools.transferOwner(
                                                    user,
                                                    json.readValue(recent.getFirst(), Draft.class));
                                    db.update("UPDATE ai_run SET task_id=? WHERE id=?", id(), run);
                                    finish(conversation, run, read, "completed");
                                    return new Started(run, task, selected, null, null);
                                }
                            }
                            if (text.matches("(?s).*(刚才|刚刚|刚存|刚建|刚加|刚保存|刚提交|电话|回访|联系).*")
                                    && text.matches("(?s).*(谁|哪家|哪个|几条|几件|几项|那批|那些).*")) {
                                var receipts =
                                        db.queryForList(
                                                """
SELECT body_json FROM ai_message WHERE conversation_id=? AND role_name='assistant'
AND body_json->>'$.blocks[0].tone'='success' AND created_at>=NOW(3)-INTERVAL 30 MINUTE
AND (?=0 OR body_json->'$.blocks[0].linkedPlan' IS NOT NULL)
ORDER BY seq DESC LIMIT 1
""",
                                                String.class,
                                                conversation,
                                                text.matches(".*(?:电话|回访|联系).*(?:谁|哪家|哪个).*")
                                                        ? 1
                                                        : 0);
                                if (!receipts.isEmpty()) {
                                    var receipt =
                                            tools.readReceipt(
                                                    user, json.readTree(receipts.getFirst()), text);
                                    if (receipt != null) {
                                        db.update(
                                                "UPDATE ai_run SET task_id=? WHERE id=?",
                                                id(),
                                                run);
                                        finish(conversation, run, receipt, "completed");
                                        return new Started(run, task, selected, null, null);
                                    }
                                }
                            }
                            if (prior != null) {
                                Reply response = changes == null ? tools.continueCard(user, prior, text)
                                        : tools.prepare(user, "plan_create", changes);
                                if (response != null) {
                                    if (!drafts.fresh(row.get("last_message").toString()))
                                        response = tools.resume(user, prior);
                                    finish(
                                            conversation,
                                            run,
                                            response,
                                            response.draft() == null ? "completed" : "waiting");
                                    return new Started(run, task, selected, null, null);
                                }
                            }
                            history.add(new UserMessage(text));
                            return new Started(run, task, selected, history, prior);
                        });
        if (start.context() != null)
            Thread.startVirtualThread(
                    () -> {
                        var live =
                                new Live(
                                        new StringBuffer(),
                                        new java.util.concurrent.atomic.AtomicReference<>(
                                                new Progress("understand", "正在理解你的请求")),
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
                            var separate = new java.util.concurrent.atomic.AtomicBoolean();
                            String outcome;
                            try {
                                reply =
                                        agent.run(
                                                start.selected(),
                                                start.runId(),
                                                session,
                                                start.taskId(),
                                                start.context(),
                                                start.previousDraft(),
                                                tools.assignment(user, start.previousDraft(), text),
                                                parts -> {
                                                    var steps =
                                                            TaskPlanner.plans(
                                                                    parts,
                                                                    java.time.LocalDate.parse(
                                                                            tools.today()),
                                                                    true);
                                                    return steps.size() < 2
                                                            ? null
                                                            : TaskFlow.start(tools, user, steps);
                                                },
                                                clauses ->
                                                        CompositePlanner.resolve(
                                                                tools,
                                                                user,
                                                                text,
                                                                start.previousDraft(),
                                                                clauses),
                                                () -> separate.set(true),
                                                live.stage()::set);
                                outcome = waiting(reply) ? "waiting" : "completed";
                            } catch (Exception e) {
                                reply =
                                        Reply.say(
                                                e instanceof ManagementException
                                                        ? e.getMessage()
                                                        : "助手暂时不可用，请稍后重试");
                                outcome = "failed";
                            }
                            if ("failed".equals(outcome)
                                    && start.previousDraft() != null
                                    && tools.writable(user, start.previousDraft().tool())) {
                                // Keep the last valid version as the only resumable draft. No write
                                // is offered on this message.
                                var retry = new ArrayList<>(reply.blocks());
                                retry.add(text("刚才的草稿仍在。恢复后请核对资料，本次补充尚未保存。"));
                                var buttons =
                                        List.of(
                                                AiView.action(
                                                        "resume", "继续办理", "primary", List.of()),
                                                AiView.action(
                                                        "cancel", "取消", "secondary", List.of()));
                                retry.add(buttons(buttons));
                                reply = new Reply(retry, buttons, start.previousDraft());
                                separate.set(false);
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
                                                && (separate.get()
                                                        || result.draft() == null
                                                        || !start.previousDraft()
                                                                .tool()
                                                                .equals(result.draft().tool()))) {
                                            separateRun(start.runId());
                                        }
                                        finish(conversation, start.runId(), result, end);
                                    });
                        } finally {
                            liveRuns.remove(start.runId(), live);
                        }
                    });
        return Map.of("runId", start.runId(), "taskId", start.taskId());
    }

    private static Reply cancel(Draft draft) {
        return draft.flow() != null ? draft.flow().cancel() : Reply.say(CANCELLED);
    }

    private static boolean waiting(Reply reply) {
        return reply.draft() != null
                && reply.actions().stream()
                        .anyMatch(action -> "command".equals(action.get("kind")));
    }

    private Reply recentPlan(
            ManagementUser user, String conversation, JsonNode previous, String text) {
        var first = previous.path("blocks").path(0);
        boolean undo =
                "success".equals(first.path("tone").asString(""))
                        && text.matches(
                                "^(?:[^。！?？]{0,32}[，,])?(?:还是|帮我|把它|先)*(?:放回去|放回待办|恢复成未完成)[吧。！!]*$")
                        && !text.matches(".*(不要|不用|取消|别放|不必).*");
        boolean check =
                CANCELLED.equals(first.path("text").asString(""))
                        && text.matches("^(?:刚才|刚刚)?(?:那条|那项|那条计划|这个计划)还在[吧吗？?。]*$");
        if (!undo && !check) return null;
        var rows =
                db.queryForList(
                        """
SELECT draft_json FROM ai_message WHERE conversation_id=? AND role_name='assistant'
AND body_json->>'$.taskId'=? AND draft_json->>'$.tool'=? AND created_at>=NOW(3)-INTERVAL 30 MINUTE
ORDER BY seq DESC LIMIT 1
""",
                        String.class,
                        conversation,
                        previous.path("taskId").asString(),
                        undo ? "plan_completion" : "plan_delete");
        if (rows.isEmpty()) return null;
        var snapshot = json.readValue(rows.getFirst(), Draft.class);
        if (undo && !"true".equals(snapshot.args().get("completed"))) return null;
        return tools.planReference(user, snapshot, undo);
    }

    private String separateRun(String run) {
        String task = id();
        db.update("UPDATE ai_usage SET task_id=? WHERE run_id=?", task, run);
        db.update("UPDATE ai_run SET task_id=? WHERE id=?", task, run);
        db.update(
                "UPDATE ai_message SET body_json=JSON_SET(body_json,'$.taskId',?) WHERE id=?",
                task,
                run);
        return task;
    }

    private void finish(String conversation, String run, Reply reply, String outcome) {
        var r =
                db.queryForMap(
                        "SELECT task_id,model_id FROM ai_run WHERE id=? AND conversation_id=?",
                        run,
                        conversation);
        String task = (String) r.get("task_id");
        // Interrupted runs have not determined whether the user meant to continue the old task.
        // Keep its last card, saved input and recovery handle together.
        if (reply.draft() == null
                && ("stopped".equals(outcome) || "failed".equals(outcome))
                && Boolean.TRUE.equals(
                        db.queryForObject(
                                "SELECT EXISTS(SELECT 1 FROM ai_task_draft WHERE task_id=? AND conversation_id=?)",
                                Boolean.class,
                                task,
                                conversation))) {
            task = separateRun(run);
        }
        String output = outputId(run);
        save(
                conversation,
                output,
                task,
                run,
                "assistant",
                reply,
                null,
                null,
                (String) r.get("model_id"));
        if ("failed".equals(outcome))
            db.update(
                    "UPDATE ai_message SET body_json=JSON_SET(body_json,'$.outcome','failed') WHERE"
                            + " id=?",
                    output);
        db.update("UPDATE ai_run SET outcome=?,output_id=? WHERE id=?", outcome, output, run);
        db.update(
                "UPDATE ai_conversation SET active_run=NULL,active_since=NULL WHERE id=?",
                conversation);
    }

    // A rejected write must roll back before the terminal card is recorded.
    private record Attempt(String conversation, String digest, Draft draft) {
        String tool() {
            return draft.tool();
        }
    }

    JsonNode action(ManagementUser user, String task, Submit input) {
        var attempt = new java.util.concurrent.atomic.AtomicReference<Attempt>();
        try {
            return executeAction(user, task, input, attempt);
        } catch (ManagementException failure) {
            var ref = attempt.get();
            boolean duplicate =
                    failure
                            instanceof
                            com.xinhe.nexus.management.service.AttendanceService.PendingCorrection;
            boolean denied = failure.status() == HttpStatus.FORBIDDEN;
            if (ref == null || !(duplicate || denied || failure.status() == HttpStatus.CONFLICT))
                throw failure;
            tx.executeWithoutResult(
                    st -> {
                        var owner = owned(user, ref.conversation(), true);
                        if (!input.messageId().equals(owner.get("last_message"))
                                || owner.get("active_run") != null) return;
                        var c = new Cards("操作未提交", Cards.Icon.clock, "");
                        boolean review = ref.tool().equals("oa_review");
                        if (!denied && (duplicate || review)) {
                            var link =
                                    c.route(
                                            duplicate ? "correction.list" : "approval.list",
                                            Map.of(),
                                            duplicate ? "查看申请" : "查看最新状态");
                            c.buttons(link);
                        }
                        var card = c.build(null);
                        var blocks = new ArrayList<Map<String, Object>>();
                        var notice =
                                status(
                                        denied
                                                ? "当前已无权办理此事项"
                                                : duplicate
                                                        ? "当天已有待审核的补卡申请"
                                                        : review
                                                                ? "申请已处理或审批环节已变化"
                                                                : ref.draft()
                                                                                .args()
                                                                                .containsKey(
                                                                                        "_snapshot")
                                                                        ? "记录或权限已变化，本批未提交。请重新查询核对。"
                                                                        : "操作已失效，请重新核对",
                                        "warning");
                        notice.put(
                                "reason",
                                denied ? "forbidden" : duplicate ? "duplicate" : "conflict");
                        blocks.add(notice);
                        if (!card.actions().isEmpty()) blocks.addAll(card.blocks());
                        String output = id();
                        save(
                                ref.conversation(),
                                output,
                                task,
                                null,
                                "assistant",
                                ref.draft().flow() != null && !denied
                                        ? ref.draft()
                                                .flow()
                                                .interrupted(tools.today(), "资料已变化，本步骤未提交。")
                                        : new Reply(blocks, card.actions(), null),
                                input.clientActionId(),
                                ref.digest(),
                                null);
                        db.update(
                                "UPDATE ai_message SET body_json=JSON_SET(body_json,'$.replaces',?)"
                                        + " WHERE id=?",
                                input.messageId(),
                                output);
                    });
            throw failure;
        }
    }

    // Serialize against a late arriving submit. Rechecking only invalidates the old card
    // and generates a new preview. It can never commit a business operation.
    void recheck(ManagementUser user, String conversation, String key, String original) {
        clientId(key);
        clientId(original);
        tx.executeWithoutResult(
                st -> {
                    var owner = owned(user, conversation, true);
                    if (owner.get("active_run") != null) throw conflict("上一轮仍在处理中");
                    if (!original.equals(owner.get("last_message"))) return;
                    Integer seen =
                            db.queryForObject(
                                    "SELECT COUNT(*) FROM ai_message WHERE conversation_id=? AND"
                                            + " request_id=?",
                                    Integer.class,
                                    conversation,
                                    key);
                    if (seen != null && seen > 0) return;
                    var row =
                            db.queryForMap(
                                    "SELECT body_json, draft_json FROM ai_message WHERE id=? AND"
                                            + " role_name='assistant' AND conversation_id=?",
                                    original,
                                    conversation);
                    var body = json.readTree(row.get("body_json").toString());
                    if (row.get("draft_json") == null
                            || body.path("actions")
                                    .valueStream()
                                    .noneMatch(a -> "confirm".equals(a.path("id").asString(""))))
                        throw conflict("操作已失效，请查看最新消息");
                    var draft = json.readValue(row.get("draft_json").toString(), Draft.class);
                    var reply =
                            !tools.writable(user, draft.tool())
                                    ? Reply.say("当前已无权办理此事项，原操作已失效。")
                                    : !drafts.fresh(original)
                                            ? tools.resume(user, draft)
                                            : tools.repeatPreview(user, draft);
                    var blocks = new ArrayList<>(reply.blocks());
                    blocks.addFirst(status("原提交未生效，请重新核对。", "info"));
                    String output = id();
                    save(
                            conversation,
                            output,
                            body.path("taskId").asString(),
                            null,
                            "assistant",
                            new Reply(blocks, reply.actions(), reply.draft()),
                            null,
                            null,
                            null);
                    db.update(
                            "UPDATE ai_message SET body_json=JSON_SET(body_json,'$.replaces',?)"
                                    + " WHERE id=?",
                            original,
                            output);
                });
    }

    Map<String, Object> actionResult(ManagementUser user, String conversation, String key) {
        clientId(key);
        return tx.execute(
                st -> {
                    owned(user, conversation, true);
                    var ids =
                            db.queryForList(
                                    "SELECT id FROM ai_message WHERE conversation_id=? AND"
                                            + " request_id=? AND role_name='assistant'",
                                    String.class,
                                    conversation,
                                    key);
                    return Map.of("recorded", !ids.isEmpty());
                });
    }

    private JsonNode executeAction(
            ManagementUser user,
            String task,
            Submit input,
            java.util.concurrent.atomic.AtomicReference<Attempt> attempt) {
        clientId(input.clientActionId());
        if (input.handle() == null || input.actionId() == null || input.messageId() == null)
            throw new IllegalArgumentException("操作凭证不完整");
        // Resolve the immutable message location before the transaction. Under repeatable
        // read, taking a snapshot before the conversation lock hides a concurrent receipt.
        // owned() verifies the caller again while holding the lock.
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
        return tx.execute(
                st -> {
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
                    if (old != null) return actionReply(user, conv, old.get("body_json").toString());
                    boolean renew =
                            Set.of("refreshDraft", "discardDraft").contains(input.actionId());
                    boolean resume = renew || "resume".equals(input.actionId());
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
                    if (renew) {
                        var handle =
                                body.path("lifecycle")
                                        .path("recoveryHandle")
                                        .asString(input.messageId());
                        if (!handle.equals(input.handle())
                                || !Boolean.TRUE.equals(
                                        db.queryForObject(
                                                "SELECT EXISTS(SELECT 1 FROM ai_task_draft WHERE"
                                                        + " conversation_id=? AND task_id=? AND"
                                                        + " message_id=?)",
                                                Boolean.class,
                                                conv,
                                                task,
                                                input.messageId()))) throw conflict("草稿已关闭");
                        var source = json.readValue(m.get("draft_json").toString(), Draft.class);
                        boolean discard = "discardDraft".equals(input.actionId());
                        if (!discard && !tools.writable(user, source.tool()))
                            throw new ManagementException(HttpStatus.FORBIDDEN, "当前已无权办理此事项");
                        Reply fresh;
                        try {
                            fresh = discard ? cancel(source) : tools.resume(user, source);
                        } catch (ManagementException e) {
                            if (e.status() != HttpStatus.CONFLICT) throw e;
                            fresh =
                                    source.flow() != null
                                            ? source.flow()
                                                    .interrupted(tools.today(), "资料已变化，本步骤未提交。")
                                            : Reply.say("资料或权限已变化，请重新查询。");
                        }
                        String output = id();
                        save(
                                conv,
                                output,
                                task,
                                null,
                                "assistant",
                                fresh,
                                input.clientActionId(),
                                digest,
                                null);
                        db.update(
                                "UPDATE ai_message SET body_json=JSON_SET(body_json,'$.replaces',?)"
                                        + " WHERE id=?",
                                input.messageId(),
                                output);
                        JsonNode result =
                                json.readTree(
                                        db.queryForObject(
                                                "SELECT body_json FROM ai_message WHERE id=?",
                                                String.class,
                                                output));
                        drafts.decorate(user, conv, List.of(result));
                        return result;
                    }
                    if (!drafts.fresh(input.messageId())) throw conflict("操作已过期，请重新核对");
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
                    var forms =
                            AiInputs.read(
                                    json,
                                    body.path("blocks"),
                                    offered.path("formIds"),
                                    input.inputs());
                    boolean card = DeskTools.supports(draft.tool());
                    if (input.actionId().equals("resume")
                            || draft.flow() != null
                                    && Set.of("confirm", "cancel").contains(input.actionId()))
                        card = false;
                    if (!card) args.putAll(forms.legacy());
                    if (Set.of("confirm", "batchNext", "resume").contains(input.actionId()))
                        attempt.set(new Attempt(conv, digest, draft));
                    Reply reply =
                            card
                                    ? tools.cardAction(user, draft, input.actionId(), forms)
                                    : switch (input.actionId()) {
                                        case "cancel" -> cancel(draft);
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
                    if ("replace".equals(offered.path("update").asString(""))
                            && reply.draft() != null) {
                        db.update(
                                "UPDATE ai_message SET"
                                    + " body_json=JSON_SET(body_json,'$.revision',?,'$.replaces',?)"
                                    + " WHERE id=?",
                                input.revision() + 1,
                                input.messageId(),
                                output);
                    }
                    return actionReply(
                            user,
                            conv,
                            db.queryForObject(
                                    "SELECT body_json FROM ai_message WHERE id=?",
                                    String.class,
                                    output));
                });
    }

    private JsonNode actionReply(ManagementUser user, String conversation, String body) {
        var result = json.readTree(body);
        // Partial inputs live only in ai_task_draft, including on an idempotent replay.
        if ("EDITING".equals(result.path("lifecycle").path("status").asString("")))
            drafts.decorate(user, conversation, List.of(result));
        return result;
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
