package com.xinhe.nexus.management.service;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.auth.UserAccountRepository;
import com.xinhe.nexus.management.service.ApprovalCenterService.Kind;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class ApprovalReminderService {
    private static final Logger log = LoggerFactory.getLogger(ApprovalReminderService.class);
    private final JdbcTemplate db;
    private final UserAccountRepository accounts;
    private final ApprovalCenterService approvals;
    private final ApplicationEventPublisher events;
    private final FeishuApprovalSender sender;
    private final ApprovalReferences refs;

    public ApprovalReminderService(
            JdbcTemplate db,
            UserAccountRepository accounts,
            ApprovalCenterService approvals,
            ApplicationEventPublisher events,
            FeishuApprovalSender sender,
            ApprovalReferences refs) {
        this.refs = refs;
        this.sender = sender;
        this.db = db;
        this.accounts = accounts;
        this.approvals = approvals;
        this.events = events;
    }

    public boolean enabled(Long company) {
        return company != null
                && Boolean.TRUE.equals(
                        db.queryForObject(
                                "SELECT approval_feishu_reminders FROM sys_company WHERE id=?",
                                Boolean.class,
                                company));
    }

    public void configure(ManagementUser user, boolean enabled) {
        if (user.companyId() == null || !user.roles().contains("COMPANY_ADMIN"))
            throw new ManagementException(HttpStatus.FORBIDDEN, "需要公司管理员权限");
        db.update(
                "UPDATE sys_company SET approval_feishu_reminders=? WHERE id=?",
                enabled,
                user.companyId());
    }

    @Transactional
    public String nudge(ManagementUser user, Kind kind, long id, String expectedNode) {
        if (!enabled(user.companyId()))
            throw new ManagementException(HttpStatus.CONFLICT, "公司未开启审核飞书提醒");
        var node = refs.current(user.companyId(), kind, id, false);
        if (node == null || node.owner() != user.id())
            throw new ManagementException(HttpStatus.NOT_FOUND, "申请不存在或无权操作");
        if (!node.status().equals(expectedNode)
                || !List.of(
                                "PENDING_MANAGER",
                                "PENDING_FINAL",
                                "PENDING",
                                "REVIEWING",
                                "PENDING_APPROVAL")
                        .contains(expectedNode))
            throw new ManagementException(HttpStatus.CONFLICT, "审核节点已变化，请刷新页面");
        String attempt = UUID.randomUUID().toString();
        events.publishEvent(
                new ApprovalReminder(
                        user.companyId(),
                        kind,
                        id,
                        expectedNode,
                        ApprovalReminder.Trigger.NUDGE,
                        node.revision(),
                        attempt));
        return attempt;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> history(ManagementUser user, Long company, Kind kind, long id) {
        Long target = company == null ? user.companyId() : company;
        if (target == null) throw new ManagementException(HttpStatus.NOT_FOUND, "无权查看提醒记录");
        var node = refs.current(target, kind, id, false);
        if (node == null) throw new ManagementException(HttpStatus.NOT_FOUND, "无权查看提醒记录");
        boolean own = target.equals(user.companyId()) && node.owner() == user.id();
        if (!own) {
            var actors = accounts.approvalAccounts(user).stream()
                    .filter(a -> target.equals(a.companyId())).toList();
            own = actors.stream().anyMatch(a -> a.id() == node.owner());
            if (!own && actors.stream().noneMatch(a -> approvals.hasPendingTask(a, kind, id)))
                throw new ManagementException(HttpStatus.NOT_FOUND, "无权查看提醒记录");
        }
        var rows =
                db.queryForList(
                        """
SELECT attempt, revision, node, trigger_type AS triggerType, recipient_name AS name,
       CASE WHEN status='SENDING' AND updated_at < NOW() - INTERVAL 5 MINUTE
            THEN 'UNKNOWN' ELSE status END AS status,
       DATE_FORMAT(updated_at,'%Y-%m-%d %H:%i:%s') AS time
FROM approval_reminder_delivery
WHERE company_id=? AND kind=? AND document_id=?
ORDER BY started_at DESC, id DESC
""",
                        target, kind.name(), id);
        // The outbox exists at approval time, even before the first delivery attempt.
        List<Map<String, Object>> copies = List.of();
        if (own && (kind == Kind.ERP ? "OPEN" : "APPROVED").equals(node.status())) {
            int revision = node.revision() - (kind == Kind.SALES || kind == Kind.ERP ? 1 : 0);
            copies = db.queryForList("""
                    SELECT u.display_name AS name, r.status, r.attempts,
                           (SELECT DATE_FORMAT(MAX(d.updated_at),'%Y-%m-%d %H:%i:%s')
                            FROM approval_reminder_delivery d
                            WHERE d.company_id=r.company_id AND d.kind=r.kind AND d.document_id=r.document_id
                              AND d.revision=r.revision AND d.recipient=r.recipient AND d.trigger_type='CC') AS time
                    FROM approval_cc_recipient r JOIN sys_user u ON u.id=r.recipient
                    WHERE r.company_id=? AND r.kind=? AND r.document_id=? AND r.revision=?
                      AND r.applicant=? AND r.active=1 AND r.approved_at IS NOT NULL
                    ORDER BY r.recipient
                    """, target, kind.name(), id, revision, node.owner());
        }
        return Map.of("enabled", enabled(target), "revision", node.revision(), "records", rows, "copies", copies);
    }

    @Async
    @TransactionalEventListener
    public void deliver(ApprovalReminder event) {
        try {
            if (!enabled(event.company())) return;
            var node = refs.current(event.company(), event.kind(), event.id(), false);
            if (node == null
                    || node.revision() != event.revision()
                    || !node.status().equals(event.node())) return;
            if (event.result()) {
                sender.send(event, node, refs.issue(event), List.of(node.owner()));
                return;
            }
            boolean department = switch(event.kind()) {
                case LEAVE -> "PENDING_MANAGER".equals(node.status());
                case EXPENSE -> "PENDING".equals(node.status()) || ("REVIEWING".equals(node.status()) && node.reviewer()!=null);
                case CORRECTION, SALES, ERP -> true;
                default -> false;
            };
            List<Long> group = department ? db.queryForList("""
                    SELECT reviewer_id FROM org_live_reviewer WHERE company_id=? AND kind=? AND document_id=?
                    """,Long.class,event.company(),event.kind().name(),event.id()) : List.of();
            List<Long> candidates = !group.isEmpty() ? group :
                    node.reviewer() != null
                            ? List.of(node.reviewer())
                            : db.queryForList(
                                    """
SELECT DISTINCT user_id FROM sys_user_company
WHERE company_id=? AND status='ENABLED' AND deleted_at IS NULL AND user_id<>?
""",
                                    Long.class,
                                    event.company(),
                                    node.owner());
            var recipients = new java.util.ArrayList<Long>();
            for (long recipient : candidates) {
                try {
                    var account = accounts.findById(recipient);
                    if (account == null || !"ENABLED".equals(account.status())) continue;
                    var actor = accounts.toManagementUser(account, event.company());
                    if (actor == null || !approvals.hasPendingTask(actor, event.kind(), event.id()))
                        continue;
                    recipients.add(recipient);
                } catch (RuntimeException failure) {
                    log.warn(
                            "feishu_approval_failed event={} recipient={}",
                            event,
                            recipient,
                            failure);
                }
            }
            if (!recipients.isEmpty()) sender.send(event, node, refs.issue(event), recipients);
            else log.warn("feishu_approval_no_recipient event={}", event);
        } catch (RuntimeException failure) {
            log.warn("feishu_approval_failed event={}", event, failure);
        }
    }
}
