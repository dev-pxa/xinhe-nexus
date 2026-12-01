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
        var groups = new LinkedHashMap<String, Set<String>>();
        for (long account : accounts) {
            var ids =
                    db.queryForList(
                            """
SELECT i.feishu_user_id,i.open_id FROM sys_user target JOIN sys_user bound
ON (bound.id=target.id OR bound.account_link_id=target.account_link_id)
JOIN sys_feishu_identity i ON i.user_id=bound.id AND i.tenant_key=?
WHERE target.id=? AND bound.deleted_at IS NULL AND bound.status='ENABLED'
AND (i.feishu_user_id IS NOT NULL OR i.app_id=?)
""",
                            tenant,
                            account,
                            app);
            if (ids.size() != 1) {
                log.warn(
                        "feishu_binding_unavailable event={} recipient={} matches={}",
                        e,
                        account,
                        ids.size());
                continue;
            }
            var row = ids.getFirst();
            boolean legacy = row.get("feishu_user_id") == null;
            String id = (String) row.get(legacy ? "open_id" : "feishu_user_id");
            groups.computeIfAbsent(legacy ? "open_id" : "user_id", k -> new TreeSet<>()).add(id);
        }
        if (groups.isEmpty()) return;
        String url = origin.resolve("/a/" + ref).toString();
        var card = card(e, node, url);
        for (var group : groups.entrySet()) {
            var ids = List.copyOf(group.getValue());
            for (int i = 0; i < ids.size(); i += 200) {
                var chunk = ids.subList(i, Math.min(i + 200, ids.size()));
                String uuid =
                        e.trigger() == ApprovalReminder.Trigger.NUDGE
                                ? UUID.randomUUID().toString()
                                : UUID.nameUUIDFromBytes(
                                                (ref + ":" + chunk.getFirst())
                                                        .getBytes(StandardCharsets.UTF_8))
                                        .toString();
                try {
                    if (live) {
                        log.info(
                                "feishu_approval_dispatch event={} ref={} count={}",
                                e,
                                ref,
                                chunk.size());
                        client.send(ref, group.getKey(), chunk, card, uuid);
                    } else
                        log.info(
                                "feishu_approval_mock event={} count={} url={}",
                                e,
                                chunk.size(),
                                url);
                } catch (RuntimeException failure) {
                    log.warn(
                            "feishu_approval_failed event={} ref={} count={} recipient_ids={}",
                            e,
                            ref,
                            chunk.size(),
                            chunk,
                            failure);
                }
            }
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
                };
        String stage =
                switch (e.node()) {
                    case "PENDING_FINAL", "REVIEWING" -> "终审";
                    case "PENDING_MANAGER" -> node.singleAdmin() ? "审核" : "初审";
                    case "PENDING" -> e.kind() == ApprovalCenterService.Kind.EXPENSE ? "初审" : "审核";
                    default -> "审核";
                };
        boolean nudge = e.trigger() == ApprovalReminder.Trigger.NUDGE,
                approved = "APPROVED".equals(e.node());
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
