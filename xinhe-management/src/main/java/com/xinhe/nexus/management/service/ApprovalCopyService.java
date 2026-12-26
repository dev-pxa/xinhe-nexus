package com.xinhe.nexus.management.service;

import com.xinhe.nexus.management.auth.ManagementUser;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class ApprovalCopyService {
    private static final Logger log = LoggerFactory.getLogger(ApprovalCopyService.class);
    private static final Map<String,String> TITLES = Map.of(
            "LEAVE","请假申请","EXPENSE","费用报销","PROFILE","人员档案变更","CORRECTION","补打卡申请",
            "SALES","销售订单","ERP","ERP 销售订单","RETURN","销售退货申请");
    private final JdbcTemplate db;
    private final FeishuApprovalSender sender;
    private final String tenant;

    public ApprovalCopyService(JdbcTemplate db, FeishuApprovalSender sender,
                              @Value("${feishu.tenant.key:}") String tenant) {
        this.db=db;
        this.sender=sender;
        this.tenant=tenant;
    }

    public List<Map<String,Object>> options(ManagementUser user, String q, List<Long> ids, int page) {
        if (user.companyId()==null) throw new ManagementException(HttpStatus.FORBIDDEN,"请先选择公司");
        var args = new HashMap<String,Object>();
        args.put("company",user.companyId());
        args.put("owner",user.id());
        args.put("tenant",tenant);
        args.put("q",q.trim());
        args.put("offset",Math.max(0L,page-1L)*40);
        args.put("ids",ids);
        return new NamedParameterJdbcTemplate(db).queryForList("""
                SELECT * FROM (
                SELECT u.id,u.display_name AS name,
                  (SELECT o.org_name FROM sys_user_position up
                   JOIN sys_position p ON p.id=up.position_id AND p.company_id=up.company_id
                   JOIN sys_org_unit o ON o.id=p.org_unit_id AND o.company_id=up.company_id
                   WHERE up.user_id=u.id AND up.company_id=m.company_id AND up.status='ENABLED'
                   AND up.deleted_at IS NULL AND p.deleted_at IS NULL AND o.deleted_at IS NULL
                   ORDER BY up.id LIMIT 1) AS department,
                  EXISTS(SELECT 1 FROM sys_feishu_identity i JOIN sys_user b ON b.id=i.user_id
                         WHERE i.tenant_key=:tenant AND b.status='ENABLED' AND b.deleted_at IS NULL
                         AND (b.id=u.id OR b.account_link_id=u.account_link_id)) AS bound
                """ + ApprovalCopies.MEMBERS + ") opts " +
                (ids!=null && !ids.isEmpty() ? "WHERE id IN (:ids) ORDER BY name,id" :
                "WHERE LOCATE(:q,name)>0 OR LOCATE(:q,department)>0 ORDER BY name,id LIMIT 40 OFFSET :offset"),args);
    }

    private record Job(long company, String kind, long id, int revision, long recipient, long applicant,
                       String name, String companyName, String time, String ref, int attempts) {}

    // Only committed rows are visible. Claim before dispatch so multiple instances never send the same job.
    @Scheduled(fixedDelayString="${xinhe.approval-copy.delay-ms:3000}",initialDelay=5000)
    public void dispatch() {
        db.update("""
                UPDATE approval_cc_recipient SET status='UNKNOWN'
                WHERE status='SENDING' AND next_attempt<NOW(3)
                """);
        var jobs=db.query("""
                SELECT r.company_id,r.kind,r.document_id,r.revision,r.recipient,r.applicant,
                       u.display_name,c.company_name,DATE_FORMAT(r.approved_at,'%Y-%m-%d %H:%i'),
                       r.ref,r.attempts
                FROM approval_cc_recipient r JOIN sys_company c ON c.id=r.company_id JOIN sys_user u ON u.id=r.applicant
                WHERE r.active=1 AND r.status='READY' AND r.next_attempt<=NOW(3)
                ORDER BY r.next_attempt LIMIT 50
                """,(rs,i)->new Job(rs.getLong(1),rs.getString(2),rs.getLong(3),rs.getInt(4),rs.getLong(5),
                        rs.getLong(6),rs.getString(7),rs.getString(8),rs.getString(9),rs.getString(10),
                        rs.getInt(11)));
        for (var job:jobs) {
            try { send(job); }
            catch (RuntimeException ex) { log.warn("approval_copy_dispatch_failed kind={} id={}",job.kind(),job.id(),ex); }
        }
    }

    String checkRecipient(long company, long applicant, long recipient) {
        String sql = """
                SELECT CASE
                  WHEN c.deleted_at IS NOT NULL OR c.status<>'ENABLED' OR NOT c.approval_feishu_reminders
                    THEN 'DISABLED'
                  WHEN EXISTS(SELECT 1
                """ + ApprovalCopies.MEMBERS + """
                    AND u.id=:to) THEN 'SENDING'
                  ELSE 'UNAVAILABLE'
                END FROM sys_company c WHERE c.id=:company
                """;
        return new NamedParameterJdbcTemplate(db).queryForObject(sql,
                Map.of("company", company, "owner", applicant, "to", recipient), String.class);
    }

    private String retryStatus(Job job, String status) {
        return "FAILED".equals(status) && job.attempts() < 2 ? "READY" : status;
    }

    private void send(Job job) {
        // A failed eligibility check has no external side effects. Only enter SENDING
        // once the check passes and this worker wins the compare-and-set below.
        String status;
        try {
            status = checkRecipient(job.company(), job.applicant(), job.recipient());
        } catch (RuntimeException failure) {
            log.warn("approval_copy_check_failed kind={} id={}", job.kind(), job.id(), failure);
            status = retryStatus(job, "FAILED");
        }
        boolean sending = "SENDING".equals(status);
        String ref = job.ref();
        if (sending && ref == null) ref = UUID.randomUUID().toString();
        int changed = db.update("""
                UPDATE approval_cc_recipient SET status=?,ref=?,attempts=attempts+1,
                    next_attempt=NOW(3)+INTERVAL ? SECOND
                WHERE company_id=? AND kind=? AND document_id=? AND revision=? AND recipient=?
                  AND active=1 AND status='READY' AND attempts=? AND next_attempt<=NOW(3)
                """, status, ref, sending ? 300 : 30, job.company(), job.kind(), job.id(),
                job.revision(), job.recipient(), job.attempts());
        if (changed != 1 || !sending) return;

        String attempt = UUID.randomUUID().toString();
        var event = new FeishuApprovalSender.Delivery(job.company(), job.kind(), job.id(),
                job.revision(), "APPROVED", "CC", attempt);
        sender.copy(event, job.recipient(), ref, TITLES.get(job.kind()), job.name(), job.companyName(), job.time());
        var result = db.queryForList("SELECT status FROM approval_reminder_delivery WHERE attempt=? AND recipient=?",
                String.class, attempt, job.recipient());
        status = result.isEmpty() || "SENDING".equals(result.getFirst()) ? "UNKNOWN" : result.getFirst();
        db.update("""
                UPDATE approval_cc_recipient SET status=?,next_attempt=NOW(3)+INTERVAL 30 SECOND
                WHERE ref=? AND status='SENDING'
                """, retryStatus(job, status), ref);
    }
}
