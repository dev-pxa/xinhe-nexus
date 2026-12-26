package com.xinhe.nexus.management.service;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.auth.UserAccountRepository;
import java.time.LocalDate;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ApprovalCenterService {
    public enum Kind { LEAVE, CORRECTION, PROFILE, EXPENSE, SALES, ERP }
    public record Decision(Boolean approve, String opinion, Integer version, String node) {}
    private final NamedParameterJdbcTemplate db;
    private final UserAccountRepository accounts;
    private final AttendanceLeaveService leave;
    private final AttendanceService attendance;
    private final PersonalProfileService profile;
    private final ExpenseService expense;
    private final CrmSalesService sales;
    private final ErpService erp;

    public ApprovalCenterService(NamedParameterJdbcTemplate db, UserAccountRepository accounts,
        AttendanceLeaveService leave, AttendanceService attendance, PersonalProfileService profile,
        ExpenseService expense, CrmSalesService sales) {
        this(db, accounts, leave, attendance, profile, expense, sales, new ErpService(db.getJdbcTemplate()));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ApprovalCenterService(NamedParameterJdbcTemplate db, UserAccountRepository accounts,
        AttendanceLeaveService leave, AttendanceService attendance, PersonalProfileService profile,
        ExpenseService expense, CrmSalesService sales, ErpService erp) {
        this.erp = erp;
        this.db = db;
        this.accounts = accounts;
        this.leave = leave;
        this.attendance = attendance;
        this.profile = profile;
        this.expense = expense;
        this.sales = sales;
    }

    public List<String> departmentReviewers(ManagementUser user, Kind type) {
        if (user.companyId() == null) throw new ManagementException(HttpStatus.BAD_REQUEST, "请先选择公司");
        boolean admin = user.roles().contains("COMPANY_ADMIN") || user.permissions().contains("*");
        String permission = switch (type) {
            case CORRECTION -> "oa:attendance:correction:review";
            case SALES -> {
                if (!admin && !user.permissions().contains("crm:sales-order:create")
                        && !user.permissions().contains("crm:sales-order:edit")) throw unavailable();
                yield "crm:sales-order:approve";
            }
            case ERP -> {
                if (!admin && !user.permissions().contains("erp:sales-order:create")) throw unavailable();
                yield "erp:sales-order:approve";
            }
            default -> throw new ManagementException(HttpStatus.BAD_REQUEST, "不支持的申请类型");
        };
        return OrganizationApprovers.nearestAll(db.getJdbcTemplate(), user.companyId(), user.id(), permission)
                .stream().map(row -> String.valueOf(row.get("name"))).toList();
    }

    // Branches project only common fields. The same predicates guard list, detail and decisions.
    private static final String APPLICANT_DEPARTMENT = """
        (SELECT GROUP_CONCAT(DISTINCT o.org_name ORDER BY o.org_name SEPARATOR '、')
         FROM sys_user_position up
         JOIN sys_position p ON p.company_id=up.company_id AND p.id=up.position_id
         JOIN sys_org_unit o ON o.company_id=p.company_id AND o.id=p.org_unit_id
         WHERE up.company_id=r.company_id AND up.user_id=u.id
         AND up.deleted_at IS NULL AND p.deleted_at IS NULL AND o.deleted_at IS NULL
         AND up.status='ENABLED' AND p.status='ENABLED' AND o.status='ENABLED')
        """;

    private String source(Kind type, ManagementUser actor) {
        boolean admin = actor.roles().contains("COMPANY_ADMIN");
        boolean all = admin || actor.permissions().contains("*");
        return switch (type) {
            case LEAVE -> """
                SELECT id,NULL documentNo,applicant_name applicantName,department_name applicantDept,start_date eventDate,
                       CASE WHEN status='PENDING_MANAGER' AND final_reviewer_id IS NULL THEN 'SINGLE_ADMIN' ELSE status END node,
                       submitted_at submittedAt,
                       COALESCE(manager_acted_at,submitted_at) queuedAt
                FROM oa_attendance_leave_request WHERE company_id=:company AND applicant_id<>:actor
                AND ((status='PENDING_MANAGER' AND %s AND (final_reviewer_id IS NOT NULL OR :admin))
                  OR (status='PENDING_FINAL' AND final_reviewer_id=:actor AND :admin))
                """.formatted(OrganizationApprovers.scope("LEAVE","oa_attendance_leave_request",":actor","manager_id=:actor"));
            case EXPENSE -> """
                SELECT r.id,r.claim_no documentNo,u.display_name applicantName,
                       (SELECT org_name FROM sys_org_unit WHERE company_id=r.company_id AND id=r.applicant_org_id) applicantDept,NULL eventDate,r.status node,r.submitted_at submittedAt,
                       COALESCE(r.first_reviewed_at,r.submitted_at) queuedAt
                FROM oa_expense_claim r JOIN sys_user u ON u.id=r.applicant_user_id
                WHERE r.company_id=:company AND r.deleted_at IS NULL AND r.applicant_user_id<>:actor
                AND ((r.status='PENDING' AND %s)
                  OR (r.status='REVIEWING' AND :finalApprove AND (r.current_reviewer_id IS NULL OR %1$s)))
                """.formatted(OrganizationApprovers.scope("EXPENSE","r",":actor","r.current_reviewer_id=:actor"));
            case CORRECTION -> all || actor.permissions().contains("oa:attendance:correction:review") ? """
                SELECT r.id,NULL documentNo,u.display_name applicantName,%s applicantDept,r.attendance_date eventDate,r.status node,r.created_at submittedAt,r.created_at queuedAt
                FROM oa_attendance_correction_request r JOIN sys_user u ON u.id=r.user_id
                WHERE r.company_id=:company AND r.user_id<>:actor AND %s AND r.status='PENDING'
                """.formatted(APPLICANT_DEPARTMENT, OrganizationApprovers.scope("CORRECTION","r",":actor","r.approver_user_id=:actor")) : null;
            case PROFILE -> admin || actor.permissions().contains("hr:profile:approve") ? """
                SELECT r.id,NULL documentNo,u.display_name applicantName,%s applicantDept,NULL eventDate,r.status node,r.created_at submittedAt,r.created_at queuedAt
                FROM hr_employee_profile_change_request r JOIN sys_user u ON u.id=r.applicant_user_id
                WHERE r.company_id=:company AND r.applicant_user_id<>:actor AND r.approver_user_id=:actor AND r.status='PENDING'
                """.formatted(APPLICANT_DEPARTMENT) : null;
            case ERP -> all || actor.permissions().contains("erp:sales-order:approve") ? """
                SELECT o.id,o.application_no documentNo,u.display_name applicantName,NULL applicantDept,NULL eventDate,
                    o.status node,o.created_at submittedAt,o.updated_at queuedAt
                FROM erp_sales_order o JOIN sys_user u ON u.id=o.created_by
                WHERE o.company_id=:company AND o.created_by<>:actor AND o.status='PENDING_APPROVAL' AND %s
                """.formatted(OrganizationApprovers.scope("ERP","o",":actor","o.approver_user_id=:actor")) : null;
            case SALES ->
                all || actor.permissions().contains("crm:sales-order:approve")
                    ? """
                SELECT o.id,o.application_no documentNo,u.display_name applicantName,NULL applicantDept,NULL eventDate,o.approval_status node,o.created_at submittedAt,o.updated_at queuedAt
                FROM crm_sales_order o JOIN sys_user u ON u.id=o.created_by
                WHERE o.company_id=:company AND o.created_by<>:actor AND o.approval_status='PENDING_APPROVAL' AND (
                """ + sales.salesOrderManagerScope(actor) + ")"
                    : null;
        };
    }

    boolean hasPendingTask(ManagementUser actor, Kind type, long id) {
        String sql = source(type, actor);
        if (sql == null) return false;
        var args = new HashMap<>(bindings(actor));
        args.put("id", id);
        return !db.queryForList("SELECT id FROM (" + sql + ") q WHERE id=:id", args).isEmpty();
    }

    private Map<String, Object> bindings(ManagementUser actor) {
        return Map.of("actor", actor.id(), "company", actor.companyId(), "admin",
            actor.roles().contains("COMPANY_ADMIN"), "companyName", actor.companyName(), "finalApprove",
            expense.canFinalApprove(actor));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> tasks(ManagementUser user, Long company, Kind kind, String keyword, LocalDate from,
        LocalDate to, int page, int size) {
        return tasks(user, company, kind, keyword, from, to, page, size, false);
    }

    // Workbench actions operate solely as the selected account. Filter before de-duplication.
    @Transactional(readOnly = true)
    public Map<String, Object> myOaTasks(ManagementUser user, Kind kind, String keyword, int page, int size) {
        return tasks(user, user.companyId(), kind, keyword, null, null, page, size, true);
    }

    private Map<String, Object> tasks(ManagementUser user, Long company, Kind kind, String keyword, LocalDate from,
        LocalDate to, int page, int size, boolean currentOaOnly) {
        if (page < 1 || size < 1 || size > 100)
            throw new ManagementException(HttpStatus.BAD_REQUEST, "分页参数无效");
        var args = new HashMap<String, Object>();
        var branches = new ArrayList<String>();
        var companies = new LinkedHashMap<Long, String>();
        for (var actor : accounts.approvalAccounts(user)) {
            if (currentOaOnly && actor.id() != user.id()) continue;
            companies.put(actor.companyId(), actor.companyName());
            if (company != null && !company.equals(actor.companyId()))
                continue;
            for (Kind type : Kind.values()) {
                if (currentOaOnly && (type == Kind.SALES || type==Kind.ERP)) continue;
                if (kind != null && type != kind)
                    continue;
                String sql = source(type, actor);
                if (sql == null)
                    continue;
                String suffix = "_" + actor.id() + "_" + actor.companyId();
                String branch = "SELECT q.*, :company companyId,:companyName companyName,:actor accountId,'" + type
                    + "' type FROM (" + sql + ") q";
                // Scope bind variables per company membership in the union.
                branches.add(branch.replaceAll(":(\\w+)", ":$1" + suffix));
                bindings(actor).forEach((key, value) -> args.put(key + suffix, value));
            }
        }
        String filter = " WHERE 1=1";
        if (keyword != null && !keyword.isBlank()) {
            filter += " AND (LOCATE(:keyword,documentNo)>0 OR LOCATE(:keyword,applicantName)>0)";
            args.put("keyword", keyword.strip());
        }
        if (from != null) {
            filter += " AND submittedAt>=:fromDate";
            args.put("fromDate", from);
        }
        if (to != null) {
            filter += " AND submittedAt<:untilDate";
            args.put("untilDate", to.plusDays(1));
        }
        // A linked identity can have two eligible assignments in the same company.
        // Count one business item, keeping one eligible local account for its action.
        String union = String.join(" UNION ALL ", branches);
        String query =
            " FROM (SELECT t.*,ROW_NUMBER() OVER (PARTITION BY companyId,type,id ORDER BY accountId) assignmentRank"
            + " FROM (" + union + ") t) tasks" + filter + " AND assignmentRank=1";
        args.put("size", size);
        args.put("offset", (long) (page - 1) * size);
        return Map.of("companies",
            companies.entrySet().stream().map(c -> Map.of("id", c.getKey(), "name", c.getValue())).toList(), "total",
            branches.isEmpty() ? 0L : db.queryForObject("SELECT COUNT(*)" + query, args, Long.class), "items",
            branches.isEmpty()
                ? List.of()
                : db.queryForList(
                      "SELECT id,documentNo,applicantName,node,submittedAt,companyId,companyName,accountId,type"
                          + (currentOaOnly ? ",applicantDept,eventDate" : "")
                          + query + " ORDER BY queuedAt,companyId,type,id,accountId LIMIT :size OFFSET :offset",
                      args));
    }

    private record Task(ManagementUser actor, Map<String, Object> row) {}
    private Task pending(ManagementUser user, long company, long account, Kind type, long id) {
        var actor = accounts.approvalAccounts(user)
                        .stream()
                        .filter(a -> a.id() == account && a.companyId() == company)
                        .findFirst()
                        .orElseThrow(this::unavailable);
        String sql = source(type, actor);
        if (sql == null)
            throw unavailable();
        var args = new HashMap<>(bindings(actor));
        args.put("id", id);
        var rows = db.queryForList("SELECT * FROM (" + sql + ") q WHERE id=:id", args);
        if (rows.isEmpty())
            throw unavailable();
        return new Task(actor, rows.get(0));
    }

    private ManagementException unavailable() {
        return new ManagementException(HttpStatus.CONFLICT, "事项已处理、已撤回或当前账号无审核权限");
    }

    @Transactional(readOnly = true)
    public Map<String, Object> detail(ManagementUser user, long company, long account, Kind type, long id) {
        var task = pending(user, company, account, type, id);
        task.row().put("companyId",company);
        task.row().put("type", type.name());
        var data = new HashMap<>(documentData(task.actor(), type, id));
        if (type!=Kind.PROFILE && !"PENDING_FINAL".equals(task.row().get("node")) && !"REVIEWING".equals(task.row().get("node"))) {
            var names=db.queryForList("""
                    SELECT reviewer_name FROM org_live_reviewer WHERE company_id=:company AND kind=:kind
                    AND document_id=:id ORDER BY reviewer_id
                    """,Map.of("company",company,"kind",type.name(),"id",id),String.class);
            if (!names.isEmpty()) data.put("candidateNames",String.join("、",names)+(names.size()>1?"（任一人审批）":""));
        }
        data.put("ccNames",ApprovalCopies.names(db.getJdbcTemplate(),company,type.name(),id));
        return Map.of("companyName", task.actor().companyName(), "task", task.row(), "data", data);
    }

    Map<String,Object> copiedChange(long company, long id) {
        return profile.copiedChange(company,id);
    }

    public List<String> validateCopies(ManagementUser actor, List<Long> ids) {
        return ApprovalCopies.validate(db.getJdbcTemplate(),actor,ids);
    }

    Map<String,Object> documentData(ManagementUser actor, Kind type, long id) {
        var args = Map.of("company", actor.companyId(), "id", id);
        return switch (type) {
            case EXPENSE -> expense.detail(actor, id);
            case LEAVE -> leave.detail(actor, id);
            case ERP -> erp.orderDetail(actor,id);
            case SALES -> sales.orderDetail(actor, id);
            case PROFILE ->
                db.queryForMap("SELECT review_comment reviewComment,before_data beforeData,after_data afterData FROM "
                               + "hr_employee_profile_change_request WHERE company_id=:company AND id=:id",
                    args);
            case CORRECTION ->
                db.queryForMap("SELECT review_comment reviewComment,attendance_date attendanceDate,requested_punch_time "
                               + "requestedPunchTime,punch_type punchType,location_address locationAddress,reason, "
                               + "reviewed_at reviewedAt,(SELECT display_name FROM sys_user WHERE id=reviewed_by) reviewerName "
                               + "FROM oa_attendance_correction_request WHERE company_id=:company AND id=:id",
                    args);
        };
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void decide(ManagementUser user, long company, long account, Kind type, long id, Decision decision) {
        var task = pending(user, company, account, type, id);
        var actor = task.actor();
        if (decision.approve() == null
            || (!decision.approve() && (decision.opinion() == null || decision.opinion().isBlank())))
            throw new ManagementException(HttpStatus.BAD_REQUEST, "请选择审核结果并填写驳回原因");
        if (!Objects.equals(task.row().get("node"), decision.node()))
            throw unavailable();
        switch (type) {
            case LEAVE ->
                leave.review(actor, id, new AttendanceLeaveService.Decision(decision.approve(), decision.opinion()));
            case PROFILE -> profile.decide(actor, id, decision.approve(), decision.opinion());
            case CORRECTION -> attendance.decideCorrection(actor, id, decision.approve(), decision.opinion());
            case EXPENSE -> {
                if (decision.version() == null)
                    throw unavailable();
                expense.review(
                    actor, id, decision.approve() ? "APPROVE" : "REJECT", decision.opinion(), decision.version());
            }
            case ERP -> {
                var version = db.queryForObject("SELECT version FROM erp_sales_order WHERE company_id=:company AND id=:id FOR UPDATE",
                        Map.of("company",company,"id",id),Integer.class);
                if (!Objects.equals(version,decision.version())) throw unavailable();
                erp.decideOrder(actor,id,decision.approve(),decision.opinion());
            }
            case SALES -> {
                var version = db.queryForObject(
                    "SELECT version FROM crm_sales_order WHERE company_id=:company AND id=:id FOR UPDATE",
                    Map.of("company", company, "id", id), Integer.class);
                if (!Objects.equals(version, decision.version()))
                    throw unavailable();
                sales.decide(actor, id, decision.approve(), decision.opinion());
            }
        }
    }

    @Transactional(readOnly = true)
    public AttendanceLeaveService.Attachment leaveAttachment(
        ManagementUser user, long company, long account, long id) {
        return leave.download(pending(user, company, account, Kind.LEAVE, id).actor(), id);
    }

    @Transactional(readOnly = true)
    public org.springframework.http.ResponseEntity<org.springframework.core.io.Resource> receipt(
        ManagementUser user, long company, long account, long id, long attachment) {
        var actor = pending(user, company, account, Kind.EXPENSE, id).actor();
        return documentReceipt(actor, id, attachment);
    }

    org.springframework.http.ResponseEntity<org.springframework.core.io.Resource> documentReceipt(ManagementUser actor, long id, long attachment) {
        var matching = db.queryForList(
            "SELECT id FROM oa_expense_attachment WHERE claim_id=:id AND id=:attachment AND deleted_at IS NULL",
            Map.of("id", id, "attachment", attachment));
        if (matching.isEmpty())
            throw unavailable();
        return org.springframework.http.ResponseEntity.ok()
            .header("Cache-Control", "private, no-store")
            .header("X-Content-Type-Options", "nosniff")
            .contentType(org.springframework.http.MediaType.parseMediaType(expense.contentType(actor, attachment)))
            .body(expense.resource(actor, attachment));
    }
}
