package com.xinhe.nexus.management.service;

import com.xinhe.nexus.management.auth.*;
import com.xinhe.nexus.management.service.ApprovalCenterService.Kind;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.*;

@Service
public class ApprovalReferences {
    private final JdbcTemplate db;
    private final UserAccountRepository accounts;
    private final ApprovalCenterService center;
    private final AttendanceLeaveService leave;

    ApprovalReferences(
            JdbcTemplate db,
            UserAccountRepository accounts,
            ApprovalCenterService center,
            AttendanceLeaveService leave) {
        this.db = db;
        this.accounts = accounts;
        this.center = center;
        this.leave = leave;
    }

    record Node(
            long owner,
            String status,
            Long reviewer,
            int revision,
            String documentNo,
            String submittedAt,
            String actedAt,
            boolean singleAdmin,
            BigDecimal totalAmount) {}

    Node current(long company, Kind kind, long id, boolean lock) {
        String sql =
                switch (kind) {
                    case LEAVE ->
                            "SELECT"
                                + " applicant_id,status,IF(status='PENDING_FINAL',final_reviewer_id,manager_id),0,NULL,submitted_at,COALESCE(final_acted_at,manager_acted_at),final_reviewer_id"
                                + " IS NULL,NULL FROM oa_attendance_leave_request";
                    case CORRECTION ->
                            "SELECT user_id,status,approver_user_id,0,NULL,created_at,reviewed_at,0,NULL"
                                + " FROM oa_attendance_correction_request";
                    case PROFILE ->
                            "SELECT"
                                + " applicant_user_id,status,approver_user_id,0,NULL,created_at,reviewed_at,0,NULL"
                                + " FROM hr_employee_profile_change_request";
                    case EXPENSE ->
                            "SELECT"
                                + " applicant_user_id,status,current_reviewer_id,approval_round,claim_no,submitted_at,COALESCE(approved_at,rejected_at),0,total_amount"
                                + " FROM oa_expense_claim";
                    case ERP -> "SELECT created_by,status,approver_user_id,version,application_no,created_at,updated_at,0,total_amount FROM erp_sales_order";
                    case SALES ->
                            "SELECT"
                                + " created_by,approval_status,NULL,version,application_no,created_at,updated_at,0,total_amount"
                                + " FROM crm_sales_order";
                };
        return db.query(
                sql
                        + " WHERE company_id=? AND id=?"
                        + (kind == Kind.EXPENSE ? " AND deleted_at IS NULL" : "")
                        + (lock ? " FOR UPDATE" : ""),
                rs ->
                        rs.next()
                                ? new Node(
                                        rs.getLong(1),
                                        rs.getString(2),
                                        rs.getObject(3, Long.class),
                                        rs.getInt(4),
                                        rs.getString(5),
                                        rs.getString(6),
                                        rs.getString(7),
                                        rs.getBoolean(8),
                                        rs.getBigDecimal(9))
                                : null,
                company,
                id);
    }

    String issue(ApprovalReminder e) {
        String purpose = e.result() ? "RESULT" : "REVIEW";
        db.update(
                """
INSERT INTO approval_reference(ref,company_id,kind,document_id,revision,node,purpose)
VALUES(?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE ref=ref
""",
                UUID.randomUUID().toString(),
                e.company(),
                e.kind().name(),
                e.id(),
                e.revision(),
                e.node(),
                purpose);
        return db.queryForObject(
                """
SELECT ref FROM approval_reference WHERE company_id=? AND kind=? AND document_id=? AND revision=? AND node=? AND purpose=?
""",
                String.class,
                e.company(),
                e.kind().name(),
                e.id(),
                e.revision(),
                e.node(),
                purpose);
    }

    private record Resolved(ApprovalReminder event, Node node, ManagementUser actor) {}

    private ManagementException unavailable() {
        return new ManagementException(HttpStatus.CONFLICT, "该待办已结束或当前账号无权访问");
    }

    private Resolved resolve(ManagementUser user, String ref, boolean lock) {
        var rows =
                db.query(
                        "SELECT * FROM approval_reference WHERE ref=?",
                        (rs, i) ->
                                new ApprovalReminder(
                                        rs.getLong("company_id"),
                                        Kind.valueOf(rs.getString("kind")),
                                        rs.getLong("document_id"),
                                        rs.getString("node"),
                                        "RESULT".equals(rs.getString("purpose"))
                                                ? ApprovalReminder.Trigger.RESULT
                                                : ApprovalReminder.Trigger.AUTOMATIC,
                                        rs.getInt("revision")),
                        ref);
        if (rows.isEmpty()) throw unavailable();
        var e = rows.getFirst();
        var n = current(e.company(), e.kind(), e.id(), lock);
        if (n == null || n.revision() != e.revision() || !n.status().equals(e.node()))
            throw unavailable();
        return accounts.approvalAccounts(user).stream()
                .filter(a -> a.companyId() == e.company())
                .filter(
                        a ->
                                e.result()
                                        ? a.id() == n.owner()
                                        : center.hasPendingTask(a, e.kind(), e.id()))
                .map(a -> new Resolved(e, n, a))
                .findFirst()
                .orElseThrow(this::unavailable);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> detail(ManagementUser user, String ref) {
        var r = resolve(user, ref, false);
        var e = r.event();
        if (!e.result()) return center.detail(user, e.company(), r.actor().id(), e.kind(), e.id());
        var task = new HashMap<String, Object>();
        task.put("companyId",e.company());
        task.put("type", e.kind());
        task.put("id", e.id());
        task.put("node", e.node());
        task.put("documentNo", r.node().documentNo());
        task.put("submittedAt", r.node().submittedAt());
        task.put("applicantName", r.actor().name());
        return Map.of(
                "resultOnly",
                true,
                "companyName",
                r.actor().companyName(),
                "task",
                task,
                "data",
                center.documentData(r.actor(), e.kind(), e.id()));
    }

    @Transactional
    public void decide(ManagementUser user, String ref, ApprovalCenterService.Decision decision) {
        var r = resolve(user, ref, true);
        if (r.event().result()) throw unavailable();
        center.decide(
                user,
                r.event().company(),
                r.actor().id(),
                r.event().kind(),
                r.event().id(),
                decision);
    }

    @Transactional(readOnly = true)
    public AttendanceLeaveService.Attachment attachment(ManagementUser user, String ref) {
        var r = resolve(user, ref, false);
        if (r.event().kind() != Kind.LEAVE) throw unavailable();
        return leave.download(r.actor(), r.event().id());
    }

    @Transactional(readOnly = true)
    public org.springframework.http.ResponseEntity<org.springframework.core.io.Resource> receipt(
            ManagementUser user, String ref, long attachment) {
        var r = resolve(user, ref, false);
        if (r.event().kind() != Kind.EXPENSE) throw unavailable();
        return center.documentReceipt(r.actor(), r.event().id(), attachment);
    }
}
