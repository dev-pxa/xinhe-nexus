package com.xinhe.nexus.management.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Component
class FeishuApprovalSender {
    private static final Logger log = LoggerFactory.getLogger(FeishuApprovalSender.class);
    private final JdbcTemplate db;
    private final FeishuBotClient client;
    private final URI origin;
    private final String tenant, app;
    private final boolean live;

    FeishuApprovalSender(
            JdbcTemplate db,
            FeishuBotClient client,
            @Value("${feishu.redirect.uri:https://nexus.glowlink.ren/api/auth/feishu/callback}")
                    URI callback,
            @Value("${feishu.tenant.key:}") String tenant,
            @Value("${feishu.app.id:}") String app,
            @Value("${feishu.reminders.live:false}") boolean live) {
        this.db = db;
        this.client = client;
        this.origin = callback.resolve("/");
        this.tenant = tenant;
        this.app = app;
        this.live = live;
    }

    void send(ApprovalReminder e, ApprovalReferences.Node node, String ref, List<Long> accounts) {
        dispatch(new Delivery(e.company(), e.kind().name(), e.id(), e.revision(), e.node(),
                e.trigger().name(), e.attempt()), ref, accounts, () -> card(e,node,origin.resolve("/a/"+ref).toString()));
    }

    record Delivery(long company, String kind, long id, int revision, String node, String trigger, String attempt) {}

    void copy(Delivery event, long recipient, String ref, String title, String applicant, String company,
              String approvedAt) {
        dispatch(event, ref, List.of(recipient), () -> Map.of(
            "schema", "2.0",
            "header", Map.of("template","green","title",Map.of("tag","plain_text","content","【抄送】"+title+"已通过")),
            "body", Map.of("elements", List.of(
                Map.of("tag","div","text",Map.of("tag","plain_text","content",
                    applicant+"的"+title+"已通过终审，无需您处理。\n所属公司　"+company+"\n通过时间　"+approvedAt)),
                Map.of("tag","button","type","primary","text",Map.of("tag","plain_text","content","查看详情"),
                    "behaviors", List.of(Map.of("type","open_url","default_url",origin.resolve("/a/"+ref).toString())))))));
    }

    private void dispatch(Delivery e, String ref, List<Long> accounts,
                          java.util.function.Supplier<Map<String,Object>> buildCard) {
        String attempt = e.attempt() == null ? UUID.randomUUID().toString() : e.attempt();
        try {
            db.batchUpdate(
                    """
INSERT INTO approval_reminder_delivery
  (company_id,kind,document_id,revision,node,attempt,trigger_type,recipient,recipient_name,status)
SELECT ?,?,?,?,?,?,?,id,display_name,'SENDING' FROM sys_user WHERE id=?
""",
                    accounts,
                    200,
                    (ps, account) -> {
                        ps.setLong(1, e.company());
                        ps.setString(2, e.kind());
                        ps.setLong(3, e.id());
                        ps.setInt(4, e.revision());
                        ps.setString(5, e.node());
                        ps.setString(6, attempt);
                        ps.setString(7, e.trigger());
                        ps.setLong(8, account);
                    });
        } catch (RuntimeException failure) {
            log.warn("feishu_history_failed attempt={}", attempt, failure);
        }
        var groups = new LinkedHashMap<String, Map<String, List<Long>>>();
        for (long account : accounts) {
            try {
                var ids =
                        db.queryForList(
                                """
SELECT i.feishu_user_id,i.open_id,i.app_id FROM sys_user target JOIN sys_user bound
ON (bound.id=target.id OR bound.account_link_id=target.account_link_id)
JOIN sys_feishu_identity i ON i.user_id=bound.id AND i.tenant_key=?
WHERE target.id=? AND bound.deleted_at IS NULL AND bound.status='ENABLED'
""",
                                tenant,
                                account);
                if (ids.size() != 1) {
                    log.warn(
                            "feishu_binding_unavailable attempt={} recipient={} matches={}",
                            attempt,
                            account,
                            ids.size());
                    outcome(attempt, List.of(account), ids.isEmpty() ? "UNBOUND" : "UNAVAILABLE");
                    continue;
                }
                var row = ids.getFirst();
                boolean legacy = row.get("feishu_user_id") == null;
                if (legacy && !app.equals(row.get("app_id"))) {
                    outcome(attempt, List.of(account), "UNAVAILABLE");
                    continue;
                }
                String id = (String) row.get(legacy ? "open_id" : "feishu_user_id");
                groups.computeIfAbsent(legacy ? "open_id" : "user_id", k -> new TreeMap<>())
                        .computeIfAbsent(id, k -> new ArrayList<>())
                        .add(account);
            } catch (RuntimeException failure) {
                log.warn(
                        "feishu_binding_check_failed attempt={} recipient={}",
                        attempt,
                        account,
                        failure);
                outcome(attempt, List.of(account), "FAILED");
            }
        }
        if (groups.isEmpty()) return;
        Map<String, Object> card;
        try {
            card = buildCard.get();
        } catch (RuntimeException failure) {
            log.warn("feishu_approval_card_failed attempt={}", attempt, failure);
            for (var group : groups.values())
                for (var recipients : group.values()) outcome(attempt, recipients, "FAILED");
            return;
        }
        for (var group : groups.entrySet()) {
            var ids = List.copyOf(group.getValue().keySet());
            for (int i = 0; i < ids.size(); i += 200) {
                var chunk = ids.subList(i, Math.min(i + 200, ids.size()));
                String uuid =
                        "NUDGE".equals(e.trigger())
                                ? UUID.randomUUID().toString()
                                : UUID.nameUUIDFromBytes(
                                                (ref + ":" + chunk.getFirst())
                                                        .getBytes(StandardCharsets.UTF_8))
                                        .toString();
                Set<String> rejected = Set.of();
                String status = "MOCK";
                try {
                    if (live) {
                        log.info(
                                "feishu_approval_dispatch event={} ref={} attempt={} count={}",
                                e,
                                ref,
                                attempt,
                                chunk.size());
                        rejected = client.send(ref, group.getKey(), chunk, card, uuid);
                        status = "SENT";
                    } else
                        log.info(
                                "feishu_approval_mock event={} attempt={} count={}",
                                e,
                                attempt,
                                chunk.size());
                } catch (RuntimeException failure) {
                    log.warn(
                            "feishu_approval_failed event={} ref={} attempt={} count={}"
                                + " recipient_ids={}",
                            e,
                            ref,
                            attempt,
                            chunk.size(),
                            chunk,
                            failure);
                    status = failure instanceof FeishuBotClient.Unconfirmed ? "UNKNOWN" : "FAILED";
                }
                var acceptedAccounts = new ArrayList<Long>();
                var invalidAccounts = new ArrayList<Long>();
                for (String id : chunk) {
                    var bucket = rejected.contains(id) ? invalidAccounts : acceptedAccounts;
                    bucket.addAll(group.getValue().get(id));
                }
                if (!acceptedAccounts.isEmpty()) outcome(attempt, acceptedAccounts, status);
                if (!invalidAccounts.isEmpty()) outcome(attempt, invalidAccounts, "INVALID");
            }
        }
    }

    private void outcome(String attempt, List<Long> accounts, String status) {
        try {
            db.batchUpdate(
                    "UPDATE approval_reminder_delivery SET status=?,updated_at=CURRENT_TIMESTAMP(3)"
                        + " WHERE attempt=? AND recipient=?",
                    accounts,
                    200,
                    (ps, account) -> {
                        ps.setString(1, status);
                        ps.setString(2, attempt);
                        ps.setLong(3, account);
                    });
        } catch (RuntimeException failure) {
            log.warn("feishu_history_failed attempt={} status={}", attempt, status, failure);
        }
    }

    private String rejectionStage(ApprovalReminder e, ApprovalReferences.Node node) {
        if (e.kind() == ApprovalCenterService.Kind.EXPENSE) {
            var stages =
                    db.queryForList(
                            """
SELECT node_type FROM oa_expense_approval_node
WHERE claim_id=? AND approval_round=? AND status='REJECTED' ORDER BY sequence_no DESC LIMIT 1
""",
                            String.class,
                            e.id(),
                            e.revision());
            if (!stages.isEmpty())
                return "FINAL_APPROVER".equals(stages.getFirst()) ? "在终审时" : "在部门初审时";
        } else if (e.kind() == ApprovalCenterService.Kind.LEAVE && !node.singleAdmin()) {
            var isFinal =
                    db.queryForObject(
                            "SELECT final_acted_at IS NOT NULL FROM oa_attendance_leave_request"
                                    + " WHERE company_id=? AND id=?",
                            Boolean.class,
                            e.company(),
                            e.id());
            return Boolean.TRUE.equals(isFinal) ? "在终审时" : "在初审时";
        }
        return "";
    }

    private static String markdownValue(Object value) {
        String escaped =
                String.valueOf(value)
                        .replace("\\", "\\\\")
                        .replace("\n", " ")
                        .replace("\r", " ")
                        .replace("&", "&amp;")
                        .replace("<", "&lt;")
                        .replace(">", "&gt;");
        for (String marker : List.of("*", "_", "[", "]", "`", "~"))
            escaped = escaped.replace(marker, "\\" + marker);
        return escaped;
    }

    private Map<String, Object> card(ApprovalReminder e, ApprovalReferences.Node node, String url) {
        var names =
                db.queryForMap(
                        "SELECT u.display_name applicant,c.company_name company FROM sys_user u"
                                + " JOIN sys_company c ON c.id=? WHERE u.id=?",
                        e.company(),
                        node.owner());
        String kind =
                switch (e.kind()) {
                    case LEAVE -> "请假申请";
                    case CORRECTION -> "补打卡";
                    case PROFILE -> "档案变更";
                    case EXPENSE -> "费用报销";
                    case SALES -> "销售订单";
                    case ERP -> "ERP 销售订单";
                };
        String stage =
                switch (e.node()) {
                    case "PENDING_FINAL", "REVIEWING" -> "终审";
                    case "PENDING_MANAGER" -> node.singleAdmin() ? "审核" : "初审";
                    case "PENDING" -> e.kind() == ApprovalCenterService.Kind.EXPENSE ? "初审" : "审核";
                    default -> "审核";
                };
        boolean nudge = e.trigger() == ApprovalReminder.Trigger.NUDGE,
                approved = "APPROVED".equals(e.node()) || "OPEN".equals(e.node());
        String title =
                kind + (e.result() ? (approved ? "已通过" : "已驳回") : nudge ? " · 催办提醒" : "待" + stage);
        String intro;
        if (e.result()) {
            if (approved) intro = "您的" + kind + "已完成审批。";
            else intro = "您的" + kind + rejectionStage(e, node) + "已被驳回，请查看审批意见。";
        } else if (nudge) {
            intro = names.get("applicant") + "提醒您处理这份" + kind + "，当前待" + stage + "。";
        } else {
            intro = names.get("applicant") + "的" + kind + "已进入" + stage + "，请您处理。";
        }
        String numberLabel = e.kind() == ApprovalCenterService.Kind.EXPENSE ? "报销单号" : "单据编号";
        String fields = "**所属公司**　" + markdownValue(names.get("company"));
        if (node.documentNo() != null)
            fields += "\n**" + numberLabel + "**　" + markdownValue(node.documentNo());
        if (!e.result() && node.totalAmount() != null)
            fields += String.format(Locale.CHINA, "\n**总金额**　¥%,.2f", node.totalAmount());
        String time = e.result() ? node.actedAt() : node.submittedAt();
        if (time != null) fields += "\n**" + (e.result() ? "处理时间" : "提交时间") + "**　" + time;
        var button =
                Map.of(
                        "tag",
                        "button",
                        "type",
                        "primary",
                        "text",
                        Map.of("tag", "plain_text", "content", e.result() ? "查看申请" : "去审核"),
                        "behaviors",
                        List.of(Map.of("type", "open_url", "default_url", url)));
        return Map.of(
                "schema",
                "2.0",
                "header",
                Map.of(
                        "template",
                        e.result() ? (approved ? "green" : "red") : (nudge ? "orange" : "blue"),
                        "title",
                        Map.of("tag", "plain_text", "content", title)),
                "body",
                Map.of(
                        "elements",
                        List.of(
                                Map.of(
                                        "tag",
                                        "div",
                                        "text",
                                        Map.of("tag", "plain_text", "content", intro)),
                                Map.of("tag", "markdown", "content", fields),
                                button)));
    }
}
