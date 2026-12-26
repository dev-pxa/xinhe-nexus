package com.xinhe.nexus.management.service;

import com.xinhe.nexus.management.service.ApprovalCenterService.Kind;
import java.util.List;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Reassign a pending department step only after its last eligible reviewer leaves. */
@Service
public class OrgReviewRecovery {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ApplicationEventPublisher events;

    public OrgReviewRecovery(JdbcTemplate db, PlatformTransactionManager transactions, ApplicationEventPublisher events) {
        this.db=db;
        tx=new TransactionTemplate(transactions);
        tx.setIsolationLevel(TransactionTemplate.ISOLATION_READ_COMMITTED);
        this.events=events;
    }

    private record Step(Kind kind,String table,String statusColumn,String status,String revision,String assigned) {}
    private static final List<Step> STEPS=List.of(
            new Step(Kind.CORRECTION,"oa_attendance_correction_request","status","PENDING","0","approver_user_id"),
            new Step(Kind.LEAVE,"oa_attendance_leave_request","status","PENDING_MANAGER","0","manager_id"),
            new Step(Kind.EXPENSE,"oa_expense_claim","status","PENDING","approval_round","current_reviewer_id"),
            new Step(Kind.EXPENSE,"oa_expense_claim","status","REVIEWING","approval_round","current_reviewer_id"),
            new Step(Kind.SALES,"crm_sales_order","approval_status","PENDING_APPROVAL","version","approver_user_id"),
            new Step(Kind.ERP,"erp_sales_order","status","PENDING_APPROVAL","version","approver_user_id")
    );

    @Scheduled(initialDelay=60000, fixedDelay=60000)
    public void recover() {
        for (Step step:STEPS) {
            String pending=" FROM "+step.table()+" d JOIN org_review_candidate c ON c.company_id=d.company_id "
                    +"AND c.document_id=d.id AND c.kind=? WHERE d."+step.statusColumn()+"=? "
                    +"AND NOT EXISTS (SELECT 1 FROM org_live_reviewer l WHERE l.company_id=c.company_id "
                    +"AND l.kind=c.kind AND l.document_id=c.document_id"
                    +(step.kind()==Kind.LEAVE ? " AND (d.final_reviewer_id IS NOT NULL OR EXISTS (SELECT 1 FROM sys_user_company uc WHERE uc.company_id=d.company_id AND uc.user_id=l.reviewer_id AND uc.is_company_admin=1))" : "")
                    +")";
            boolean directFinal = step.status().equals("REVIEWING");
            if (directFinal) pending += " AND d.current_reviewer_id IS NOT NULL AND c.required_permission='oa:expense:approve'";
            String lockedPending = pending + " AND d.company_id=? AND d.id=? FOR UPDATE";
            var missing=db.queryForList("SELECT DISTINCT d.company_id,d.id"+pending,step.kind().name(),step.status());
            for (var row:missing) {
                long company=((Number)row.get("company_id")).longValue(), id=((Number)row.get("id")).longValue();
                tx.executeWithoutResult(status -> {
                    var rows=db.queryForList("SELECT c.applicant_id,c.required_permission,"+step.revision()+" AS rev"+lockedPending,step.kind().name(),step.status(),company,id);
                    if (rows.isEmpty()) return;
                    long applicant=((Number)rows.getFirst().get("applicant_id")).longValue();
                    String permission=(String)rows.getFirst().get("required_permission");
                    int revision=((Number)rows.getFirst().get("rev")).intValue();
                    var people=OrganizationApprovers.nearestAll(db,company,applicant,permission);
                    if (people.isEmpty()) return;
                    var first=people.getFirst();
                    String names=OrganizationApprovers.names(people);
                    if (step.kind()==Kind.LEAVE) {
                        Long terminal=db.queryForObject("SELECT final_reviewer_id FROM oa_attendance_leave_request WHERE id=?", Long.class,id);
                        if (terminal==null && people.stream().anyMatch(m->((Number)m.get("managerIsAdmin")).intValue()==0)) {
                            var admins=db.queryForList("SELECT user_id FROM sys_user_company WHERE company_id=? AND is_company_admin=1 AND EXISTS(SELECT 1 FROM sys_user u WHERE u.id=sys_user_company.user_id AND u.status='ENABLED' AND u.deleted_at IS NULL) "
                                    +"AND user_id<>? AND status='ENABLED' AND deleted_at IS NULL ORDER BY id",Long.class,company,applicant);
                            if (admins.isEmpty()) return;
                            db.update("UPDATE oa_attendance_leave_request SET final_reviewer_id=?,final_reviewer_name="
                                    +"(SELECT display_name FROM sys_user WHERE id=?) WHERE id=?",admins.getFirst(),admins.getFirst(),id);
                        }
                        db.update("UPDATE oa_attendance_leave_request SET manager_name=? WHERE id=?",names,id);
                    }
                    if (step.kind()==Kind.EXPENSE)
                        db.update("""
                                UPDATE oa_expense_approval_node SET reviewer_user_id=?,reviewer_name_snapshot=?,
                                  org_unit_id=?,org_name_snapshot=?,reviewer_position_id=?,reviewer_position_name_snapshot=?
                                WHERE claim_id=? AND approval_round=? AND node_type=? AND status='PENDING'
                                """,first.get("id"),names,first.get("orgUnitId"),first.get("orgName"),first.get("managerPositionId"),
                                first.get("reviewerPositionName"),id,revision,directFinal?"FINAL_APPROVER":"DEPARTMENT_MANAGER");
                    if (step.kind()==Kind.ERP)
                        db.update("UPDATE erp_sales_order_approval SET approver_user_id=? WHERE company_id=? AND order_id=? AND decision='PENDING'",
                                first.get("id"),company,id);
                    db.update("UPDATE "+step.table()+" SET "+step.assigned()+"=? WHERE company_id=? AND id=?",first.get("id"),company,id);
                    OrganizationApprovers.snapshot(db,company,step.kind().name(),id,applicant,people,permission);
                    events.publishEvent(new ApprovalReminder(company,step.kind(),id,step.status(),ApprovalReminder.Trigger.AUTOMATIC,revision));
                });
            }
        }
    }
}
