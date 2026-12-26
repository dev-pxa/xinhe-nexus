package com.xinhe.nexus.management.service;

import com.xinhe.nexus.management.auth.ManagementUser;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import java.sql.Statement;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.web.multipart.MultipartFile;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.io.IOException;
import java.util.UUID;

/**
 * CRM 首期业务服务。所有读取都以当前用户公司作为强制租户边界；
 * 行级可见范围来自岗位权限，而不是固定的“销售”角色。
 */
@Service
public class CrmService {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final Set<String> DAILY_PLAN_PRIORITIES = Set.of("CRITICAL", "IMPORTANT", "URGENT", "ROUTINE");
    private static final String PLAN_ITEM_NAME = "COALESCE(i.plan_name, NULLIF(LEFT(TRIM(i.content_text), 120), ''), '未命名计划项')";
    private static final String PLAN_ITEM_SOURCE = """
            FROM $item i JOIN $plan source
              ON source.company_id=i.company_id AND source.id=i.$parent AND source.deleted_at IS NULL
            """;
    private static final String PLAN_ITEM_ASSOCIATIONS = """
            LEFT JOIN sys_user owner ON owner.id=source.owner_user_id
            LEFT JOIN sys_user assignee ON assignee.id=i.assignee_user_id
            LEFT JOIN sys_user collaborator ON collaborator.id=i.collaborator_user_id
            LEFT JOIN crm_customer c ON c.id=i.customer_id AND c.company_id=i.company_id AND c.deleted_at IS NULL
            """;
    private static final String PLAN_ITEM_OWNERS = """
            source.owner_user_id AS ownerId, i.assignee_user_id AS assigneeUserId,
            COALESCE(assignee.display_name, owner.display_name) AS ownerName,
            CASE WHEN i.assignee_user_id IS NOT NULL THEN owner.display_name END AS assignerName,
            """;
    private static final String PLAN_ITEM_CARRYOVER_POLICY =
            " CROSS JOIN crm_daily_plan_carryover_policy policy ";
    // 启用前只接上最近一个实际录入过计划项的日期，之后未完成计划继续参与顺延。
    private static final String PLAN_ITEM_DISPLAY_DATE = """
            CASE WHEN source.$date < ?
                AND (i.is_completed=0 OR (i.completed_at >= ? AND i.completed_at < ?))
                AND (source.$date >= policy.start_date OR source.$date = (
                    SELECT MAX(previous.$date) FROM $plan previous
                    WHERE previous.company_id=source.company_id AND previous.owner_user_id=source.owner_user_id
                        AND previous.$date < policy.start_date AND previous.deleted_at IS NULL
                        AND EXISTS (SELECT 1 FROM $item entry
                            WHERE entry.company_id=previous.company_id AND entry.$parent=previous.id)))
                THEN ? ELSE source.$date END
            """;
    private final JdbcTemplate db;
    private final Path uploadRoot;
    private final Clock clock;

    @Autowired
    public CrmService(JdbcTemplate db, @Value("${xinhe.crm.upload-dir:/data/uploads/crm}") String uploadDir) {
        this(db, uploadDir, Clock.system(BUSINESS_ZONE));
    }

    CrmService(JdbcTemplate db, String uploadDir, Clock clock) {
        this.db = db;
        this.uploadRoot = Path.of(uploadDir).toAbsolutePath().normalize();
        this.clock = clock.withZone(BUSINESS_ZONE);
    }

    public enum PlanPeriod {
        DAILY("crm_daily_plan", "daily_plan_id", "plan_date", 1),
        WEEKLY("crm_weekly_plan", "weekly_plan_id", "week_start", 2);

        private final String table;
        private final String parentColumn;
        private final String dateColumn;
        private final int policyId;

        PlanPeriod(String table, String parentColumn, String dateColumn, int policyId) {
            this.table = table;
            this.parentColumn = parentColumn;
            this.dateColumn = dateColumn;
            this.policyId = policyId;
        }

        private String sql(String template) {
            return template.replace("$item", table + "_item").replace("$plan", table)
                    .replace("$parent", parentColumn).replace("$date", dateColumn);
        }

        private LocalDate start(LocalDate date) {
            return this == WEEKLY ? date.with(DayOfWeek.MONDAY) : date;
        }

        private LocalDate endExclusive(LocalDate start) {
            return this == WEEKLY ? start.plusWeeks(1) : start.plusDays(1);
        }
    }

    private static List<Object> planItemDisplayDateArgs(PlanPeriod period, LocalDate start) {
        return List.of(start, start.atStartOfDay(), period.endExclusive(start).atStartOfDay(), start);
    }

    public List<Map<String,Object>> customers(ManagementUser u, String keyword, String phone, Long ownerUserId, Long categoryId, Boolean favorite) {
        access(u, "crm:customer:view");
        String scope = customerScope(u);
        StringBuilder sql = new StringBuilder("""
            WITH RECURSIVE category_paths (id,parent_id,category_path) AS (
              SELECT id,parent_id,CAST(category_name AS CHAR(2000)) FROM crm_customer_category WHERE company_id=? AND parent_id IS NULL AND deleted_at IS NULL
              UNION ALL
              SELECT child.id,child.parent_id,CONCAT(parent.category_path,' / ',child.category_name)
              FROM crm_customer_category child JOIN category_paths parent ON child.parent_id=parent.id
              WHERE child.company_id=? AND child.deleted_at IS NULL
            )
            SELECT c.id,c.version,c.customer_no customerNo,c.customer_name customerName,c.phone,
                   c.owner_user_id ownerUserId,ou.display_name ownerName,
                   CASE WHEN ou.status <> 'ENABLED' OR ou.deleted_at IS NOT NULL
                              OR ouc.status <> 'ENABLED' OR ouc.deleted_at IS NOT NULL
                        THEN 'DEPARTED' ELSE 'ACTIVE' END ownerStatus,
                   c.category_id categoryId,cat.category_path categoryPath,
                   CASE WHEN fav.id IS NULL THEN FALSE ELSE TRUE END isFavorite,
                   0 AS contractCount
            FROM crm_customer c LEFT JOIN sys_user ou ON ou.id=c.owner_user_id
            LEFT JOIN sys_user_company ouc ON ouc.user_id=c.owner_user_id AND ouc.company_id=c.company_id
            LEFT JOIN category_paths cat ON cat.id=c.category_id
            LEFT JOIN crm_customer_favorite fav ON fav.company_id=c.company_id AND fav.customer_id=c.id AND fav.user_id=? AND fav.deleted_at IS NULL
            WHERE c.company_id=? AND c.deleted_at IS NULL AND %s
            """.formatted(scope));
        List<Object> args = new java.util.ArrayList<>(List.of(u.companyId(),u.companyId(),u.id(),u.companyId()));
        String search=blankToNull(keyword);
        if(search!=null){sql.append(" AND c.customer_name LIKE CONCAT('%',?,'%')");args.add(search);}
        String phoneSearch=blankToNull(phone);
        if(phoneSearch!=null){sql.append(" AND c.phone LIKE CONCAT('%',?,'%')");args.add(phoneSearch);}
        if(ownerUserId!=null){sql.append(" AND c.owner_user_id=?");args.add(ownerUserId);}
        if(categoryId!=null){sql.append(" AND c.category_id=?");args.add(categoryId);}
        if(Boolean.TRUE.equals(favorite))sql.append(" AND fav.id IS NOT NULL");
        if(Boolean.FALSE.equals(favorite))sql.append(" AND fav.id IS NULL");
        sql.append(" ORDER BY c.updated_at DESC");
        return db.queryForList(sql.toString(),args.toArray());
    }

    /** Corrections never replace the original communication or advance its contact time. */
    private static final String EFFECTIVE_CONTACT = """
            NOT EXISTS (SELECT 1 FROM crm_follow_up newer WHERE newer.company_id=f.company_id
                  AND newer.correction_of_id=COALESCE(f.correction_of_id,f.id) AND newer.id>f.id)
            """;

    public List<Map<String,Object>> inactiveCustomers(ManagementUser u, LocalDate through) {
        access(u,"crm:customer:view");
        access(u,"crm:followup:view");
        return db.queryForList("""
            SELECT c.id,c.customer_name customerName,c.customer_no customerNo,c.version,
                   DATE(c.created_at) opened,DATE(l.lastContact) lastContact
              FROM crm_customer c LEFT JOIN (
                SELECT company_id,customer_id,MAX(occurred_at) lastContact FROM crm_follow_up
                 WHERE company_id=? AND correction_of_id IS NULL GROUP BY company_id, customer_id
              ) l ON l.customer_id=c.id AND c.company_id=l.company_id
             WHERE c.company_id=? AND c.owner_user_id=? AND c.deleted_at IS NULL
               AND COALESCE(l.lastContact,c.created_at) < ?
             ORDER BY lastContact IS NULL,lastContact,c.id
            """, u.companyId(),u.companyId(),u.id(),through.plusDays(1));
    }

    public List<Map<String,Object>> personalContacts(ManagementUser u, LocalDate from, LocalDate until) {
        access(u,"crm:customer:view");
        access(u,"crm:followup:view");
        return db.queryForList("""
            SELECT c.id,c.customer_name customerName,f.occurred_at occurredAt
              FROM crm_customer c JOIN crm_follow_up f ON c.company_id=f.company_id AND c.id=f.customer_id
             WHERE c.company_id=? AND c.deleted_at IS NULL AND f.created_by=? AND f.correction_of_id IS NULL
               AND f.occurred_at>=? AND f.occurred_at<? AND
            """ + customerScope(u) + " ORDER BY f.occurred_at,f.id", u.companyId(),u.id(),from,until);
    }

    public List<Map<String,Object>> personalNewCustomers(ManagementUser u, LocalDate from, LocalDate until) {
        access(u,"crm:customer:view");
        return db.queryForList("""
            SELECT c.id,c.customer_name customerName FROM crm_customer c WHERE c.company_id=? AND c.created_by=?
              AND c.created_at>=? AND c.created_at<? AND c.deleted_at IS NULL AND
            """ + customerScope(u) + " ORDER BY c.id", u.companyId(),u.id(),from,until);
    }

    public List<Map<String,Object>> finishedByMe(ManagementUser u,PlanPeriod period,LocalDate from,LocalDate until) {
        access(u,"crm:plan:view");
        return db.queryForList(period.sql("SELECT i.id, " + PLAN_ITEM_NAME + " AS name,i.completed_at completedAt " +
                PLAN_ITEM_SOURCE + PLAN_ITEM_ASSOCIATIONS + """
                WHERE i.company_id=? AND i.completed_by=? AND i.is_completed=1 AND i.deleted_at IS NULL
                  AND i.completed_at>=? AND i.completed_at<? AND
                """ + planItemScope(u) + " ORDER BY i.completed_at,i.id"), u.companyId(),u.id(),from,until);
    }

    @Transactional
    public void correctFollowup(ManagementUser u,long customerId,long expected,String field,String value) {
        access(u,"crm:followup:view");
        access(u,"crm:followup:create");
        ensureCustomerVisible(u,customerId);
        var row=db.queryForList("""
            SELECT COALESCE(correction_of_id,id) root FROM crm_follow_up
             WHERE company_id=? AND customer_id=? AND id=? AND created_by=? FOR UPDATE
            """,u.companyId(),customerId,expected,u.id());
        if(row.isEmpty()) throw new ManagementException(HttpStatus.FORBIDDEN,"仅可更正本人登记的跟进");
        long root=((Number)row.getFirst().get("root")).longValue();
        var current=db.queryForObject("""
            SELECT id FROM crm_follow_up WHERE company_id=? AND customer_id=? AND (id=? OR correction_of_id=?)
             ORDER BY id DESC LIMIT 1 FOR UPDATE
            """, Long.class,u.companyId(),customerId,root,root);
        if(!Objects.equals(current,expected)) throw new ManagementException(HttpStatus.CONFLICT,"跟进已更新，请重新核对");
        String column = switch(field){
            case "content" -> "content";
            case "feedback" -> "customer_feedback";
            case "amount" -> "quote_amount";
            case "next" -> "next_action";
            case "when" -> "next_action_at";
            case "commitment" -> "commitment";
            default -> throw new IllegalArgumentException("请选择更正字段");
        };
        Object replacement=required(value,"更正内容");
        if(field.equals("amount")){
            var amount=new java.math.BigDecimal(value);
            if(amount.signum()<0 || amount.scale()>2 || amount.precision()-amount.scale()>16) throw new IllegalArgumentException("请核对金额");
            replacement=amount;
        }
        if(field.equals("when")) replacement=normalizeDateTime(value);
        String fields="company_id,customer_id,occurred_at,method,content,customer_feedback,quote_summary,quote_amount,commitment,next_action,next_action_at,created_by";
        String select=java.util.Arrays.stream(fields.split(",")).map(k->k.equals(column)?"?":k).collect(java.util.stream.Collectors.joining(","));
        db.update("INSERT INTO crm_follow_up("+fields+",correction_of_id) SELECT "+select+",? FROM crm_follow_up WHERE company_id=? AND id=?",replacement,root,u.companyId(),expected);
    }

    public void moveVisit(ManagementUser u,long customerId,long planId,LocalDateTime when) {
        access(u,"crm:plan:edit");
        ensureCustomerVisible(u,customerId);
        if(db.update("UPDATE crm_follow_up_plan SET scheduled_at=? WHERE company_id=? AND customer_id=? AND plan_item_id=?",
                when,u.companyId(),customerId,planId)!=1) throw new ManagementException(HttpStatus.CONFLICT,"关联安排已变化");
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void lockCopySource(ManagementUser u,long id,int version) {
        access(u,"crm:plan:view");
        access(u,"crm:plan:create");
        var source=db.queryForList("SELECT version FROM crm_daily_plan_item WHERE company_id=? AND id=? AND deleted_at IS NULL FOR UPDATE",Integer.class,u.companyId(),id);
        if(source.isEmpty() || source.getFirst()!=version)throw new IllegalArgumentException("原计划已变化，请重新核对");
    }

    public List<Map<String,Object>> scheduledVisits(ManagementUser u,long customerId,boolean lock) {
        access(u,"crm:plan:view");
        ensureCustomerVisible(u,customerId);
        return db.queryForList("""
                SELECT i.id,i.version,i.plan_name name,l.follow_up_id contactId,
                  TIMESTAMP(p.plan_date,TIME(l.scheduled_at)) scheduled
                FROM crm_follow_up_plan l JOIN crm_daily_plan_item i ON i.id=l.plan_item_id AND i.company_id=l.company_id
                JOIN crm_daily_plan p ON p.id=i.daily_plan_id AND p.company_id=i.company_id
                WHERE l.company_id=? AND l.customer_id=? AND i.customer_id=l.customer_id AND p.owner_user_id=?
                  AND i.deleted_at IS NULL AND p.deleted_at IS NULL AND i.is_completed=0 ORDER BY scheduled
                """+(lock?" FOR UPDATE":""),u.companyId(),customerId,u.id());
    }

    @Transactional
    public void linkVisit(ManagementUser u,long customerId,Long contactId,long planId,LocalDateTime when){
        access(u,"crm:plan:create");
        ensureCustomerVisible(u,customerId);
        db.update("INSERT INTO crm_follow_up_plan(company_id,customer_id,follow_up_id,plan_item_id,scheduled_at,created_by) VALUES (?,?,?,?,?,?)",
                u.companyId(),customerId,contactId,planId,when,u.id());
    }

    @Transactional
    public void lockCustomerVersion(ManagementUser u,long customerId,int version){
        access(u,"crm:customer:view");
        ensureCustomerVisible(u,customerId);
        if(db.queryForList("SELECT id FROM crm_customer WHERE company_id=? AND id=? AND version=? AND deleted_at IS NULL FOR UPDATE",
                u.companyId(),customerId,version).isEmpty())throw new ManagementException(HttpStatus.CONFLICT,"客户已变化，请重新核对");
    }

    /** Only the latest follow-up for a visible customer may contribute a pending reminder. */
    public List<Map<String,Object>> dueCustomers(ManagementUser u, LocalDate today) {
        access(u, "crm:customer:view");
        access(u, "crm:followup:view");
        return db.queryForList("""
            WITH last_contact AS (
                SELECT f.customer_id, f.company_id, f.next_action, f.next_action_at,
                    ROW_NUMBER() OVER(PARTITION BY f.customer_id ORDER BY f.occurred_at DESC,COALESCE(f.correction_of_id,f.id) DESC) ranking
                FROM crm_follow_up f WHERE f.company_id=? AND
            """ + EFFECTIVE_CONTACT + """
            )
            SELECT c.id,c.customer_name customerName,c.owner_user_id ownerUserId,
                f.next_action nextAction, DATE_FORMAT(f.next_action_at,'%Y-%m-%d %H:%i') dueAt
            FROM last_contact f JOIN crm_customer c ON c.id=f.customer_id AND c.company_id=f.company_id
            WHERE f.ranking=1 AND f.next_action_at<? AND c.deleted_at IS NULL AND
            """ + customerScope(u) + " ORDER BY f.next_action_at,c.id",u.companyId(),today.plusDays(1));
    }

    /** Used only for disambiguating members already authorized for the relevant CRM picker. */
    public List<Map<String,Object>> memberDepartments(ManagementUser u, boolean plan) {
        access(u,plan?"crm:plan:view":"crm:customer:view");
        return db.queryForList("""
            SELECT DISTINCT up.user_id id, org.org_name department
            FROM sys_user_position up JOIN sys_position p ON p.id=up.position_id AND p.company_id=up.company_id
            JOIN sys_org_unit org ON org.id=p.org_unit_id AND org.company_id=p.company_id
            WHERE up.company_id=? AND up.status='ENABLED' AND up.deleted_at IS NULL
              AND p.status='ENABLED' AND p.deleted_at IS NULL AND org.status='ENABLED' AND org.deleted_at IS NULL
            ORDER BY up.user_id,org.org_name
            """,u.companyId());
    }

    public Map<String,Object> customer(ManagementUser u, long id) {
        access(u,"crm:customer:view"); ensureCustomerVisible(u,id);
        Map<String,Object> result=db.queryForMap("SELECT c.id,c.customer_no customerNo,c.customer_name customerName,c.phone,c.address,c.source,c.category_id categoryId,cat.category_name categoryName,c.owner_user_id ownerUserId,ou.display_name ownerName,CASE WHEN ou.status <> 'ENABLED' OR ou.deleted_at IS NOT NULL OR ouc.status <> 'ENABLED' OR ouc.deleted_at IS NOT NULL THEN 'DEPARTED' ELSE 'ACTIVE' END ownerStatus,c.remark,c.version FROM crm_customer c LEFT JOIN sys_user ou ON ou.id=c.owner_user_id LEFT JOIN sys_user_company ouc ON ouc.user_id=c.owner_user_id AND ouc.company_id=c.company_id LEFT JOIN crm_customer_category cat ON cat.id=c.category_id AND cat.company_id=c.company_id AND cat.deleted_at IS NULL WHERE c.company_id=? AND c.id=? AND c.deleted_at IS NULL",u.companyId(),id);
        result.put("collaboratorUserIds",db.queryForList("SELECT user_id FROM crm_customer_collaborator WHERE company_id=? AND customer_id=? AND deleted_at IS NULL",Long.class,u.companyId(),id));
        return result;
    }

    /** 仅返回已具备客户查看权限的本公司员工，用作负责人/协作人下拉选择数据源。 */
    public List<Map<String,Object>> eligibleUsers(ManagementUser u){access(u,"crm:customer:view");return db.queryForList("SELECT DISTINCT us.id,us.display_name name FROM sys_user us JOIN sys_user_company uc ON uc.user_id=us.id LEFT JOIN sys_user_position up ON up.user_id=us.id AND up.company_id=uc.company_id AND up.status='ENABLED' AND up.deleted_at IS NULL LEFT JOIN sys_position_permission pp ON pp.position_id=up.position_id LEFT JOIN sys_permission pm ON pm.id=pp.permission_id WHERE uc.company_id=? AND uc.status='ENABLED' AND us.status='ENABLED' AND us.deleted_at IS NULL AND (pm.permission_code='crm:customer:view' OR EXISTS(SELECT 1 FROM sys_user_permission uperm JOIN sys_permission direct_pm ON direct_pm.id=uperm.permission_id WHERE uperm.company_id=uc.company_id AND uperm.user_id=us.id AND direct_pm.permission_code='crm:customer:view' AND direct_pm.status='ENABLED' AND direct_pm.deleted_at IS NULL) OR us.id=?) ORDER BY us.display_name",u.companyId(),u.id());}
    /** 计划协作人只能从本公司已启用且实际具备计划管理权限的用户中选择。 */
    public List<Map<String,Object>> planEligibleUsers(ManagementUser u){
        access(u,"crm:plan:view");
        return db.queryForList("SELECT DISTINCT us.id,us.display_name name FROM sys_user us JOIN sys_user_company uc ON uc.user_id=us.id LEFT JOIN sys_user_position up ON up.user_id=us.id AND up.company_id=uc.company_id AND up.status='ENABLED' AND up.deleted_at IS NULL LEFT JOIN sys_position_permission pp ON pp.position_id=up.position_id LEFT JOIN sys_permission pm ON pm.id=pp.permission_id WHERE uc.company_id=? AND uc.status='ENABLED' AND us.status='ENABLED' AND us.deleted_at IS NULL AND us.id<>? AND (uc.is_company_admin=1 OR pm.permission_code='crm:plan:view' OR EXISTS(SELECT 1 FROM sys_user_permission uperm JOIN sys_permission direct_pm ON direct_pm.id=uperm.permission_id WHERE uperm.company_id=uc.company_id AND uperm.user_id=us.id AND direct_pm.permission_code='crm:plan:view' AND direct_pm.status='ENABLED' AND direct_pm.deleted_at IS NULL)) ORDER BY us.display_name",u.companyId(),u.id());
    }
    public List<Map<String,Object>> categories(ManagementUser u){access(u,"crm:customer:view");return db.queryForList("SELECT id,parent_id parentId,category_name categoryName,sort_order sortOrder FROM crm_customer_category WHERE company_id=? AND deleted_at IS NULL ORDER BY sort_order,category_name,id",u.companyId());}
    @Transactional public long createCategory(ManagementUser u,CategoryInput input){access(u,"crm:customer:create");String name=required(input.categoryName(),"分类名称");if(input.parentId()!=null&&db.queryForList("SELECT id FROM crm_customer_category WHERE company_id=? AND id=? AND deleted_at IS NULL",u.companyId(),input.parentId()).isEmpty())throw new ManagementException(HttpStatus.BAD_REQUEST,"上级分类不存在");return insert("INSERT INTO crm_customer_category(company_id,parent_id,category_name,created_by,updated_by) VALUES(?,?,?,?,?)",u.companyId(),input.parentId(),name,u.id(),u.id());}
    @Transactional public void setFavorite(ManagementUser u,long customerId,boolean favorite){access(u,"crm:customer:view");ensureCustomerVisible(u,customerId);if(favorite)db.update("INSERT INTO crm_customer_favorite(company_id,customer_id,user_id) VALUES(?,?,?) ON DUPLICATE KEY UPDATE deleted_at=NULL,updated_at=NOW()",u.companyId(),customerId,u.id());else db.update("UPDATE crm_customer_favorite SET deleted_at=NOW(),updated_at=NOW() WHERE company_id=? AND customer_id=? AND user_id=? AND deleted_at IS NULL",u.companyId(),customerId,u.id());}
    public List<Map<String,Object>> myCustomers(ManagementUser u){access(u,"crm:customer:view");return db.queryForList("SELECT id,customer_no customerNo,customer_name customerName FROM crm_customer WHERE company_id=? AND owner_user_id=? AND deleted_at IS NULL ORDER BY customer_name",u.companyId(),u.id());}

    /** A successful handoff can revoke the current user's read access. Do not reload the customer afterwards. */
    @Transactional
    public void transferCustomer(ManagementUser user, long id, long owner, List<Long> partners, int version) {
        access(user,"crm:customer:view");
        access(user,"crm:customer:edit");
        access(user,"crm:customer:owner:edit");
        ensureCustomerVisible(user,id);
        validateAssignable(user,owner);
        if (partners != null) {
            if (partners.contains(owner) || partners.contains(user.id()))
                throw new ManagementException(HttpStatus.BAD_REQUEST,"请检查协作人，不能选择新负责人或本人");
            updateCollaborators(user,id,partners);
        }
        int changed = db.update("""
                UPDATE crm_customer SET owner_user_id=?,version=version+1,updated_by=?
                WHERE company_id=? AND id=? AND version=? AND deleted_at IS NULL AND owner_user_id<>?
                """,owner,user.id(),user.companyId(),id,version,owner);
        if(changed!=1)throw new ManagementException(HttpStatus.CONFLICT,"客户已变化，请重新核对");
    }

    @Transactional
    public void changeCustomerFields(ManagementUser u,long id,int version,Long category,List<Long> partners){
        access(u,"crm:customer:edit");
        lockCustomerVersion(u,id,version);
        if(category!=null) validateCategory(u,category);
        else if(partners!=null) updateCollaborators(u,id,partners);
        else throw new IllegalArgumentException("请选择调整内容");
        db.update("UPDATE crm_customer SET category_id=COALESCE(?,category_id),version=version+1,updated_by=? WHERE company_id=? AND id=? AND version=?",
                category,u.id(),u.companyId(),id,version);
    }

    @Transactional public Map<String,Object> saveCustomer(ManagementUser u, Long id, CustomerInput in) {
        access(u,id==null?"crm:customer:create":"crm:customer:edit");
        String name = required(in.customerName(),"客户名称");
        String phone=required(in.phone(),"联系电话");
        String address=required(in.address(),"详细地址");
        String source=required(in.source(),"来源渠道");
        validateSource(source);
        if(in.categoryId()==null)throw new ManagementException(HttpStatus.BAD_REQUEST,"客户分类不能为空");
        if(id==null) {
            validateCategory(u,in.categoryId());
            long customerId = insert("INSERT INTO crm_customer(company_id,customer_no,customer_name,phone,address,source,category_id,owner_user_id,remark,created_by,updated_by) VALUES(?,'PENDING',?,?,?,?,?,?,?,?,?)",
                u.companyId(),name,phone,address,source,in.categoryId(),u.id(),trim(in.remark()),u.id(),u.id());
            String number="KH"+String.format("%08d",customerId);
            db.update("UPDATE crm_customer SET customer_no=? WHERE id=? AND company_id=?",number,customerId,u.companyId());
            if(in.collaboratorUserIds()!=null)updateCollaborators(u,customerId,in.collaboratorUserIds());
            return Map.of("id",customerId,"customerNo",number);
        }
        ensureCustomerVisible(u,id);
        validateCategory(u,in.categoryId());
        Map<String,Object> current=customer(u,id);
        long owner=((Number)current.get("ownerUserId")).longValue();
        if(in.ownerUserId()!=null && in.ownerUserId()!=owner) {
            access(u,"crm:customer:owner:edit"); validateAssignable(u,in.ownerUserId()); owner=in.ownerUserId();
        }
        if(in.collaboratorUserIds()!=null)updateCollaborators(u,id,in.collaboratorUserIds());
        int count=db.update("UPDATE crm_customer SET customer_name=?,phone=?,address=?,source=?,category_id=?,remark=?,owner_user_id=?,version=version+1,updated_by=? WHERE company_id=? AND id=? AND version=? AND deleted_at IS NULL",
            name,phone,address,source,in.categoryId(),trim(in.remark()),owner,u.id(),u.companyId(),id,in.version()==null?((Number)current.get("version")).intValue():in.version());
        if(count!=1) throw new ManagementException(HttpStatus.CONFLICT,"客户信息已被其他人更新，请刷新后重试");
        return customer(u,id);
    }

    public List<Map<String,Object>> followups(ManagementUser u,long customerId) {
        access(u,"crm:followup:view"); ensureCustomerVisible(u,customerId);
        List<Map<String,Object>> rows=db.queryForList("SELECT f.id,COALESCE(f.correction_of_id,f.id) originalId,f.correction_of_id correctionOfId,f.created_at revisedAt,f.occurred_at occurredAt,f.method,f.content,f.customer_feedback customerFeedback,f.quote_summary quoteSummary,f.quote_amount quoteAmount,f.commitment,f.next_action nextAction,f.next_action_at nextActionAt,f.created_by createdBy,usr.display_name creatorName FROM crm_follow_up f JOIN sys_user usr ON usr.id=f.created_by WHERE f.company_id=? AND f.customer_id=? AND "+EFFECTIVE_CONTACT+" ORDER BY f.occurred_at DESC,COALESCE(f.correction_of_id,f.id) DESC",u.companyId(),customerId);
        for(Map<String,Object> row:rows)row.put("attachments",db.queryForList("SELECT id,file_name fileName,content_type contentType,file_size fileSize,uploaded_by uploadedBy,created_at createdAt FROM crm_follow_up_attachment WHERE company_id=? AND follow_up_id IN (SELECT id FROM crm_follow_up WHERE company_id=? AND (id=? OR correction_of_id=?)) AND deleted_at IS NULL ORDER BY id",u.companyId(),u.companyId(),row.get("originalId"),row.get("originalId")));
        return rows;
    }
    @Transactional public long addFollowup(ManagementUser u,long customerId,FollowupInput f) {
        access(u,"crm:followup:create"); ensureCustomerVisible(u,customerId);
        if(f.content()==null||f.content().isBlank())throw new ManagementException(HttpStatus.BAD_REQUEST,"跟进内容不能为空");
        String method=f.method()==null?"VISIT":f.method();
        if(!List.of("VISIT","PHONE","ONLINE","OTHER").contains(method))throw new ManagementException(HttpStatus.BAD_REQUEST,"跟进方式仅支持拜访、电话、线上或其他");
        return insert("INSERT INTO crm_follow_up(company_id,customer_id,occurred_at,method,content,customer_feedback,quote_summary,quote_amount,commitment,next_action,next_action_at,created_by) VALUES(?,?,COALESCE(?,NOW()),?,?,?,?,?,?,?,?,?)",
            u.companyId(),customerId,normalizeDateTime(f.occurredAt()),method,f.content().trim(),trim(f.customerFeedback()),trim(f.quoteSummary()),f.quoteAmount(),trim(f.commitment()),trim(f.nextAction()),normalizeDateTime(f.nextActionAt()),u.id());
    }
    /** 附件先校验父跟踪记录可见性，再保存到公司隔离目录并写元数据，不信任客户端提供的对象路径。 */
    @Transactional public long uploadFollowupAttachment(ManagementUser u,long followupId,MultipartFile file){
        access(u,"crm:attachment:upload");if(file==null||file.isEmpty())throw new ManagementException(HttpStatus.BAD_REQUEST,"附件不能为空");
        if(file.getSize()>20L*1024*1024)throw new ManagementException(HttpStatus.BAD_REQUEST,"单个附件不能超过20MB");
        String type=file.getContentType()==null?"":file.getContentType().toLowerCase(java.util.Locale.ROOT);
        if(!List.of("application/pdf","image/jpeg","image/png").contains(type))throw new ManagementException(HttpStatus.BAD_REQUEST,"附件仅支持PDF、JPG和PNG");
        Map<String,Object> f=db.queryForMap("SELECT customer_id customerId FROM crm_follow_up WHERE company_id=? AND id=?",u.companyId(),followupId);ensureCustomerVisible(u,((Number)f.get("customerId")).longValue());
        String name=file.getOriginalFilename()==null?"attachment":Path.of(file.getOriginalFilename()).getFileName().toString();String ext=name.contains(".")?name.substring(name.lastIndexOf('.')):"";
        String key="company/"+u.companyId()+"/"+LocalDate.now(BUSINESS_ZONE)+"/"+UUID.randomUUID()+ext;Path target=uploadRoot.resolve(key).normalize();if(!target.startsWith(uploadRoot))throw new ManagementException(HttpStatus.BAD_REQUEST,"附件路径无效");
        try{Files.createDirectories(target.getParent());Files.copy(file.getInputStream(),target,StandardCopyOption.REPLACE_EXISTING);}catch(IOException e){throw new ManagementException(HttpStatus.INTERNAL_SERVER_ERROR,"附件保存失败");}
        return insert("INSERT INTO crm_follow_up_attachment(company_id,follow_up_id,file_name,object_key,content_type,file_size,uploaded_by) VALUES(?,?,?,?,?,?,?)",u.companyId(),followupId,name,key,type,file.getSize(),u.id());
    }
    public Resource followupAttachment(ManagementUser u,long attachmentId){access(u,"crm:attachment:download");Map<String,Object> row=db.queryForMap("SELECT a.object_key objectKey,f.customer_id customerId FROM crm_follow_up_attachment a JOIN crm_follow_up f ON f.id=a.follow_up_id AND f.company_id=a.company_id WHERE a.company_id=? AND a.id=? AND a.deleted_at IS NULL",u.companyId(),attachmentId);ensureCustomerVisible(u,((Number)row.get("customerId")).longValue());Path path=uploadRoot.resolve((String)row.get("objectKey")).normalize();if(!path.startsWith(uploadRoot)||!Files.exists(path))throw new ManagementException(HttpStatus.NOT_FOUND,"附件不存在");return new FileSystemResource(path);}
    /** 获取响应 MIME 类型时同样校验附件所属客户，避免用附件 ID 探测无权客户的元数据。 */
    public String followupAttachmentContentType(ManagementUser u,long id){
        access(u,"crm:attachment:download");
        Map<String,Object> row=db.queryForMap("SELECT a.content_type contentType,f.customer_id customerId FROM crm_follow_up_attachment a JOIN crm_follow_up f ON f.id=a.follow_up_id AND f.company_id=a.company_id WHERE a.company_id=? AND a.id=? AND a.deleted_at IS NULL",u.companyId(),id);
        ensureCustomerVisible(u,((Number)row.get("customerId")).longValue());
        return (String)row.get("contentType");
    }

    public Map<String,Object> plans(ManagementUser u,int year,int month,int page,int pageSize,Long ownerUserId) {
        access(u,"crm:plan:view"); String scope=planScope(u); page=Math.max(page,1); pageSize=Math.min(Math.max(pageSize,1),100);
        LocalDate from=LocalDate.of(year,month,1),to=from.plusMonths(1); String ownerFilter=ownerUserId==null?"":" AND p.owner_user_id=?";
        List<Object> args=new java.util.ArrayList<>(List.of(u.companyId(),from,to)); if(ownerUserId!=null)args.add(ownerUserId); args.add(pageSize); args.add((page-1)*pageSize);
        List<Map<String,Object>> rows=db.queryForList("""
          SELECT p.id,DATE_FORMAT(p.plan_date,'%%Y-%%m-%%d') planDate,p.owner_user_id ownerUserId,u.display_name ownerName,
            CASE WHEN u.status <> 'ENABLED' OR u.deleted_at IS NOT NULL OR uc.status <> 'ENABLED' OR uc.deleted_at IS NOT NULL THEN 'DEPARTED' ELSE 'ACTIVE' END ownerStatus,
            COUNT(i.id) planCount,SUM(CASE WHEN i.id IS NOT NULL AND i.is_completed=0 AND p.plan_date<CURDATE() THEN 1 ELSE 0 END) delayedCount,
            CASE WHEN COUNT(i.id)=0 THEN 0 ELSE ROUND(SUM(i.is_completed=1)*100/COUNT(i.id),1) END completionRate,
            COUNT(DISTINCT i.customer_id) associatedCustomerCount,p.version
          FROM crm_daily_plan p LEFT JOIN sys_user u ON u.id=p.owner_user_id
          LEFT JOIN sys_user_company uc ON uc.user_id=p.owner_user_id AND uc.company_id=p.company_id
          LEFT JOIN crm_daily_plan_item i ON i.company_id=p.company_id AND i.deleted_at IS NULL AND i.assignee_user_id IS NULL AND
            (i.daily_plan_id=p.id OR (i.collaborator_user_id=p.owner_user_id AND EXISTS(
              SELECT 1 FROM crm_daily_plan source WHERE source.company_id=p.company_id AND source.id=i.daily_plan_id
                AND source.plan_date=p.plan_date AND source.owner_user_id<>p.owner_user_id AND source.deleted_at IS NULL)))
          WHERE p.company_id=? AND p.plan_date>=? AND p.plan_date<? AND p.deleted_at IS NULL AND %s%s
          GROUP BY p.id,p.plan_date,p.owner_user_id,u.display_name,u.status,u.deleted_at,uc.status,uc.deleted_at,p.version ORDER BY p.plan_date DESC,u.display_name LIMIT ? OFFSET ?
          """.formatted(scope,ownerFilter),args.toArray());
        long total=countPlans(u,scope,"p.plan_date>=? AND p.plan_date<?",ownerUserId,from,to);
        return Map.of("data",rows,"total",total,"page",page,"pageSize",pageSize);
    }
    public Map<String,Object> plan(ManagementUser u,long id) {
        access(u,"crm:plan:view"); ensurePlanVisible(u,id);
        // 显式序列化为 ISO 日期字符串，避免 JDBC DATE 被 Jackson 转成 UTC 时间戳后跨日显示。
        Map<String,Object> head=db.queryForMap("SELECT p.id,DATE_FORMAT(p.plan_date,'%Y-%m-%d') planDate,p.owner_user_id ownerUserId,usr.display_name ownerName,CASE WHEN usr.status <> 'ENABLED' OR usr.deleted_at IS NOT NULL OR uc.status <> 'ENABLED' OR uc.deleted_at IS NOT NULL THEN 'DEPARTED' ELSE 'ACTIVE' END ownerStatus,p.version FROM crm_daily_plan p LEFT JOIN sys_user usr ON usr.id=p.owner_user_id LEFT JOIN sys_user_company uc ON uc.user_id=p.owner_user_id AND uc.company_id=p.company_id WHERE p.company_id=? AND p.id=? AND p.deleted_at IS NULL",u.companyId(),id);
        long ownerId=((Number)head.get("ownerUserId")).longValue();
        String planDate=(String)head.get("planDate");
        List<Map<String,Object>> items=db.queryForList("SELECT i.id,i.content_html contentHtml,i.content_text contentText,i.customer_id customerId,i.collaborator_user_id collaboratorUserId,collab.display_name collaboratorName,source_owner.display_name sourceOwnerName,i.remark,i.is_completed isCompleted,i.version,i.sort_order sortOrder,CASE WHEN source.owner_user_id=? AND i.daily_plan_id=? THEN TRUE ELSE FALSE END editable FROM crm_daily_plan_item i JOIN crm_daily_plan source ON source.id=i.daily_plan_id AND source.company_id=i.company_id AND source.deleted_at IS NULL LEFT JOIN sys_user collab ON collab.id=i.collaborator_user_id LEFT JOIN sys_user source_owner ON source_owner.id=source.owner_user_id WHERE i.company_id=? AND i.deleted_at IS NULL AND i.assignee_user_id IS NULL AND (i.daily_plan_id=? OR (i.collaborator_user_id=? AND source.plan_date=? AND source.owner_user_id<>?)) ORDER BY CASE WHEN i.daily_plan_id=? THEN 0 ELSE 1 END,i.sort_order,i.id",u.id(),id,u.companyId(),id,ownerId,planDate,ownerId,id);
        head.put("items",items);return head;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> dailyPlanItems(ManagementUser user, int year, int month, int page, int pageSize, Long ownerId) {
        return planItems(PlanPeriod.DAILY, user, year, month, page, pageSize, ownerId);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> planItems(PlanPeriod frequency, ManagementUser user, int year, int month, int page, int pageSize, Long ownerId) {
        return planItems(frequency, user, year, month, page, pageSize, ownerId, null, null);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> planItems(PlanPeriod frequency, ManagementUser user, int year, int month,
            int page, int pageSize, Long ownerId, LocalDate displayDay, Boolean completed) {
        return planItems(frequency,user,year,month,page,pageSize,ownerId,displayDay,completed,false);
    }

    public List<Map<String,Object>> planOwners(ManagementUser user, PlanPeriod period) {
        access(user,"crm:plan:view");
        // Include owners of visible historical items even after a team transfer or departure.
        var result = new java.util.LinkedHashMap<Long,Map<String,Object>>();
        for (var row : dailyPlanAssignees(user,null))
            result.put(((Number)row.get("id")).longValue(),row);
        String sql = period.sql("""
                SELECT DISTINCT employee.id,employee.display_name AS name,
                  CASE WHEN employee.deleted_at IS NOT NULL OR employee.status<>'ENABLED'
                       OR member.user_id IS NULL THEN '已离职' ELSE '其他可见计划' END AS department
                """ + PLAN_ITEM_SOURCE + """
                JOIN sys_user employee ON employee.id=COALESCE(i.assignee_user_id,source.owner_user_id)
                LEFT JOIN sys_user_company member ON member.company_id=i.company_id AND member.user_id=employee.id
                  AND member.status='ENABLED' AND member.deleted_at IS NULL
                WHERE i.company_id=? AND employee.id<>? AND i.deleted_at IS NULL AND
                """ + planItemScope(user) + " ORDER BY employee.display_name");
        for (var row : db.queryForList(sql,user.companyId(),user.id()))
            result.putIfAbsent(((Number)row.get("id")).longValue(),row);
        return List.copyOf(result.values());
    }

    public Map<String,Object> planItems(PlanPeriod frequency, ManagementUser user, int year, int month,
            int page, int pageSize, Long ownerId, LocalDate displayDay, Boolean completed, boolean effectiveOwner) {
        access(user, "crm:plan:view");
        if (year < 1 || year > 9999 || month < 1 || month > 12) {
            throw new ManagementException(HttpStatus.BAD_REQUEST, "请选择有效的计划月份");
        }
        LocalDate today = LocalDate.now(clock);
        LocalDate currentStart = frequency.start(today);
        YearMonth monthFilter = YearMonth.of(year, month);
        LocalDate firstStart = frequency.start(monthFilter.atDay(1));
        LocalDate lastDay = monthFilter.atEndOfMonth();
        boolean currentMonth = monthFilter.equals(YearMonth.from(today));
        int limit = Math.clamp(pageSize, 1, 100);
        boolean ownFilter = !effectiveOwner && ownerId != null && ownerId == user.id();
        String ownerFilter = ownerId == null ? "" : ownFilter
                ? " AND (source.owner_user_id=? OR i.assignee_user_id=?)"
                : " AND COALESCE(i.assignee_user_id,source.owner_user_id)=?";
        String displayDate = currentMonth ? PLAN_ITEM_DISPLAY_DATE : "source.$date";
        String sourceDateFilter = currentMonth
                ? " AND source.$date <= ? AND (source.$date >= ? OR i.is_completed=0 OR i.completed_at >= ?)"
                : " AND source.$date BETWEEN ? AND ?";
        // Day-scoped assistant queries also match body/remark clues. The public month list stays compact.
        String searchFields = displayDay == null ? "" : "i.content_text AS contentText, i.remark, ";
        String dataset = "WITH plan_items AS (SELECT i.id, " + searchFields + PLAN_ITEM_NAME + """
                 AS name, i.version, i.priority, i.is_completed AS completed,
                """ + PLAN_ITEM_OWNERS + """
                 i.customer_id AS customerId,
                 collaborator.display_name AS collaboratorName,
                 source.$date AS source_date, source.id AS source_id, i.sort_order,
                """ + dailyItemCustomerName(user) + " AS customerName, " + displayDate + " AS display_date "
                + PLAN_ITEM_SOURCE + (currentMonth ? PLAN_ITEM_CARRYOVER_POLICY : "") + PLAN_ITEM_ASSOCIATIONS
                + " WHERE i.company_id=? AND i.deleted_at IS NULL "
                + (currentMonth ? " AND policy.id=" + frequency.policyId : "")
                + sourceDateFilter + " AND " + planItemScope(user) + ownerFilter + ") ";
        dataset = frequency.sql(dataset);
        var args = new java.util.ArrayList<Object>();
        if (currentMonth) args.addAll(planItemDisplayDateArgs(frequency, currentStart));
        args.add(user.companyId());
        if (!currentMonth) args.add(firstStart);
        args.add(lastDay);
        if (currentMonth) {
            args.add(firstStart);
            args.add(currentStart.atStartOfDay());
        }
        if (ownerId != null) args.add(ownerId);
        if (ownFilter) args.add(ownerId);
        args.add(firstStart);
        args.add(lastDay);
        String fromPeriod = " FROM plan_items WHERE display_date BETWEEN ? AND ?";
        if (displayDay != null) { fromPeriod += " AND display_date=?"; args.add(displayDay); }
        if (completed != null) { fromPeriod += " AND completed=?"; args.add(completed); }
        Long total = db.queryForObject(dataset + "SELECT COUNT(*)" + fromPeriod, Long.class, args.toArray());
        args.add(limit);
        args.add((Math.max(page, 1) - 1L) * limit);
        String searchColumns = displayDay == null ? "" : "contentText, remark, ";
        var rows = db.queryForList(dataset + "SELECT " + searchColumns + """
                id, version, name, priority, completed, ownerId, assigneeUserId, ownerName, assignerName,
                    customerId, collaboratorName, customerName,
                    DATE_FORMAT(source_date,'%Y-%m-%d') AS planDate,
                    DATE_FORMAT(source_date,'%Y-%m-%d') AS sourceDate,
                    DATE_FORMAT(display_date,'%Y-%m-%d') AS displayDate,
                    COUNT(*) OVER (PARTITION BY display_date) AS dayTotal,
                    SUM(completed) OVER (PARTITION BY display_date) AS dayCompleted
                """ + fromPeriod + """
                 ORDER BY display_date DESC, completed,
                          CASE priority WHEN 'CRITICAL' THEN 1 WHEN 'IMPORTANT' THEN 2
                              WHEN 'URGENT' THEN 3 WHEN 'ROUTINE' THEN 4 ELSE 5 END,
                          source_id, sort_order, id LIMIT ? OFFSET ?
                """, args.toArray());
        rows.forEach(item -> setPlanItemActions(user, item, currentStart));
        return Map.of("items", rows, "total", total);
    }

    public Map<String, Object> dailyPlanItem(ManagementUser user, long itemId) {
        return planItem(PlanPeriod.DAILY, user, itemId);
    }

    public Map<String, Object> planItem(PlanPeriod frequency, ManagementUser user, long itemId) {
        access(user, "crm:plan:view");
        LocalDate currentStart = frequency.start(LocalDate.now(clock));
        var args = new java.util.ArrayList<>(planItemDisplayDateArgs(frequency, currentStart));
        args.add(user.companyId());
        args.add(itemId);
        var rows = db.queryForList(frequency.sql("SELECT i.id, " + PLAN_ITEM_NAME + """
                 AS name, i.priority, i.content_html AS contentHtml, i.remark, i.version,
                 i.is_completed AS completed, i.customer_id AS customerId,
                 i.collaborator_user_id AS collaboratorUserId, collaborator.display_name AS collaboratorName,
                """ + PLAN_ITEM_OWNERS + """
                 DATE_FORMAT(source.$date,'%Y-%m-%d') AS planDate,
                 DATE_FORMAT(source.$date,'%Y-%m-%d') AS sourceDate,
                 DATE_FORMAT(
                """ + PLAN_ITEM_DISPLAY_DATE + ", '%Y-%m-%d') AS displayDate, "
                + dailyItemCustomerName(user) + " AS customerName "
                + PLAN_ITEM_SOURCE + PLAN_ITEM_CARRYOVER_POLICY + PLAN_ITEM_ASSOCIATIONS
                + " WHERE policy.id=" + frequency.policyId + " AND i.company_id=? AND i.id=? AND i.deleted_at IS NULL AND "
                + planItemScope(user)), args.toArray());
        if (rows.isEmpty()) throw dailyItemMissing();
        var item = rows.getFirst();
        setPlanItemActions(user, item, currentStart);
        return item;
    }

    private String dailyItemCustomerName(ManagementUser user) {
        return hasAccess(user, "crm:customer:view")
                ? "CASE WHEN " + customerScope(user) + " THEN c.customer_name END" : "NULL";
    }

    public Map<String, Object> dailyPlanAssignmentOptions(ManagementUser user) {
        access(user, "crm:plan:view");
        boolean manages = Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM sys_org_unit managed
                    WHERE managed.company_id=? AND managed.status='ENABLED' AND managed.deleted_at IS NULL AND
                """ + managesPlanOrg(user) + ")", Boolean.class, user.companyId()));
        return Map.of("canAssign", manages, "employees", manages ? dailyPlanAssignees(user, null) : List.of());
    }

    private String managesPlanOrg(ManagementUser user) {
        return "EXISTS (SELECT 1 FROM org_active_manager m WHERE m.company_id=managed.company_id "
                + "AND m.org_unit_id=managed.id AND m.user_id=" + user.id() + ")";
    }

    private List<Map<String, Object>> dailyPlanAssignees(ManagementUser user, Long assigneeId) {
        var args = new java.util.ArrayList<Object>(List.of(user.companyId(), user.id()));
        if (assigneeId != null) args.add(assigneeId);
        return db.queryForList("""
                SELECT DISTINCT employee.id, employee.display_name AS name, org.org_name AS department
                FROM sys_user_company member
                JOIN sys_user employee ON employee.id=member.user_id
                JOIN sys_user_position staff ON staff.company_id=member.company_id AND staff.user_id=employee.id
                JOIN sys_position staff_position ON staff_position.company_id=staff.company_id AND staff_position.id=staff.position_id
                JOIN sys_org_unit org ON org.company_id=staff_position.company_id AND org.id=staff_position.org_unit_id
                JOIN sys_org_unit managed ON managed.company_id=org.company_id
                    AND org.org_path LIKE CONCAT(managed.org_path, '%')
                WHERE member.company_id=? AND employee.id<>?
                  AND member.status='ENABLED' AND member.deleted_at IS NULL
                  AND employee.status='ENABLED' AND employee.deleted_at IS NULL
                  AND staff.status='ENABLED' AND staff.deleted_at IS NULL
                  AND staff_position.status='ENABLED' AND staff_position.deleted_at IS NULL
                  AND org.status='ENABLED' AND org.deleted_at IS NULL
                  AND managed.status='ENABLED' AND managed.deleted_at IS NULL
                  AND (member.is_company_admin=1 OR EXISTS (
                    SELECT 1 FROM sys_permission permission
                    WHERE permission.permission_code IN ('crm:plan:view','*')
                      AND permission.status='ENABLED' AND permission.deleted_at IS NULL
                      AND (EXISTS (
                        SELECT 1 FROM sys_user_position permitted
                        JOIN sys_position_permission pp ON pp.company_id=permitted.company_id AND pp.position_id=permitted.position_id
                        WHERE permitted.company_id=member.company_id AND permitted.user_id=employee.id
                          AND permitted.status='ENABLED' AND permitted.deleted_at IS NULL AND pp.permission_id=permission.id)
                      OR EXISTS (
                        SELECT 1 FROM sys_user_permission direct
                        WHERE direct.company_id=member.company_id AND direct.user_id=employee.id
                          AND direct.permission_id=permission.id))))
                  AND
                """ + managesPlanOrg(user) + (assigneeId == null ? "" : " AND employee.id=?")
                + " ORDER BY employee.display_name,employee.id", args.toArray());
    }

    private boolean setPlanItemActions(ManagementUser user, Map<String, Object> item, LocalDate currentStart) {
        boolean ownsItem = ((Number) item.get("ownerId")).longValue() == user.id();
        boolean ownedAndCurrent = ownsItem && !LocalDate.parse((String) item.get("displayDate")).isBefore(currentStart);
        Number assignee = (Number) item.get("assigneeUserId");
        item.put("canDelete", ownedAndCurrent && hasAccess(user, "crm:plan:delete"));
        item.put("canEdit", ownedAndCurrent && hasAccess(user, "crm:plan:edit"));
        item.put("canComplete", assignee != null
                ? ownsItem || assignee.longValue() == user.id()
                : ownedAndCurrent && hasAccess(user, "crm:plan:complete"));
        return ownedAndCurrent;
    }

    @Transactional
    public Map<String, Object> addDailyPlanItem(ManagementUser user, DailyPlanItemInput input) {
        return addPlanItem(PlanPeriod.DAILY, user, input);
    }

    @Transactional
    public Map<String, Object> addPlanItem(PlanPeriod frequency, ManagementUser user, DailyPlanItemInput input) {
        access(user, "crm:plan:create");
        var values = dailyItemValues(user, input, null);
        LocalDate date = requestedDate(frequency, input.planDate(), frequency.start(LocalDate.now(clock)));
        long planId = ensurePlanItemHeader(frequency, user, user.id(), date);
        int order = db.query(frequency.sql("""
                SELECT sort_order
                FROM $item WHERE company_id=? AND $parent=? AND deleted_at IS NULL
                ORDER BY sort_order DESC, id DESC LIMIT 1 FOR UPDATE
                """), rs -> rs.next() ? rs.getInt(1) + 1 : 0, user.companyId(), planId);
        long id = insert(frequency.sql("""
                INSERT INTO $item(company_id,$parent,plan_name,priority,content_html,content_text,
                    customer_id,collaborator_user_id,assignee_user_id,remark,sort_order,created_by)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """), user.companyId(), planId, values.name(), values.priority(), values.html(), values.text(),
                values.customerId(), values.collaboratorId(), values.assigneeId(), values.remark(), order, user.id());
        if (values.collaboratorId() != null) ensurePlanItemHeader(frequency, user, values.collaboratorId(), date);
        touchPlanItemHeader(frequency, user, planId);
        return Map.of("id", id, "planDate", date.toString());
    }

    @Transactional
    public void updateDailyPlanItem(ManagementUser user, long id, DailyPlanItemInput input) {
        updatePlanItem(PlanPeriod.DAILY, user, id, input);
    }

    @Transactional
    public void updatePlanItem(PlanPeriod frequency, ManagementUser user, long id, DailyPlanItemInput input) {
        access(user, "crm:plan:edit");
        var item = lockEditablePlanItem(frequency, user, id);
        var values = dailyItemValues(user, input, item);
        long oldPlan = ((Number) item.get("planId")).longValue();
        LocalDate original = (LocalDate) item.get("planDate");
        LocalDate date = requestedDate(frequency, input.planDate(), original);
        long planId = original.equals(date) ? oldPlan : ensurePlanItemHeader(frequency, user, user.id(), date);
        int updated = db.update(frequency.sql("""
                UPDATE $item SET $parent=?,plan_name=?,priority=?,content_html=?,content_text=?,
                    customer_id=?,collaborator_user_id=?,assignee_user_id=?,remark=?,version=version+1
                WHERE company_id=? AND id=? AND version=? AND deleted_at IS NULL
                """), planId, values.name(), values.priority(), values.html(), values.text(), values.customerId(),
                values.collaboratorId(), values.assigneeId(), values.remark(), user.companyId(), id, input.version());
        if (updated != 1) throw dailyItemConflict();
        if (values.collaboratorId() != null && (oldPlan != planId || !Objects.equals(values.collaboratorId(), item.get("collaboratorId")))) {
            ensurePlanItemHeader(frequency, user, values.collaboratorId(), date);
        }
        if (oldPlan != planId) touchPlanItemHeader(frequency, user, oldPlan);
        touchPlanItemHeader(frequency, user, planId);
    }

    @Transactional
    public void deleteDailyPlanItem(ManagementUser user, long id, int version) {
        deletePlanItem(PlanPeriod.DAILY, user, id, version);
    }

    @Transactional
    public void deletePlanItem(PlanPeriod frequency, ManagementUser user, long id, int version) {
        access(user, "crm:plan:delete");
        var item = lockEditablePlanItem(frequency, user, id);
        if (db.update(frequency.sql("""
                UPDATE $item SET deleted_at=NOW(),version=version+1
                WHERE company_id=? AND id=? AND version=? AND deleted_at IS NULL
                """), user.companyId(), id, version) != 1) throw dailyItemConflict();
        touchPlanItemHeader(frequency, user, ((Number) item.get("planId")).longValue());
    }

    private String planItemScope(ManagementUser user) {
        return """
                (i.assignee_user_id=%d OR EXISTS (SELECT 1 FROM $plan p
                  WHERE p.company_id=source.company_id AND p.$date=source.$date AND p.deleted_at IS NULL
                    AND (p.id=source.id OR p.owner_user_id=i.collaborator_user_id) AND
                """.formatted(user.id()) + planScope(user) + "))";
    }

    private LocalDate requestedDate(PlanPeriod period, LocalDate requested, LocalDate original) {
        if (requested == null || requested.equals(original)) return original;
        LocalDate today = LocalDate.now(clock);
        if (period == PlanPeriod.WEEKLY || requested.isBefore(today))
            throw new ManagementException(HttpStatus.BAD_REQUEST, "每日计划日期请选择今天或以后，每周计划归入本周");
        return requested;
    }

    private long ensurePlanItemHeader(PlanPeriod frequency, ManagementUser user, long ownerId, LocalDate date) {
        db.update(frequency.sql("""
                INSERT INTO $plan(company_id,owner_user_id,owner_org_id,$date,created_by,updated_by)
                VALUES(?,?,(SELECT p.org_unit_id FROM sys_user_position up JOIN sys_position p ON p.id=up.position_id
                    WHERE up.company_id=? AND up.user_id=? AND up.status='ENABLED' AND up.deleted_at IS NULL
                    ORDER BY up.id LIMIT 1),?,?,?)
                ON DUPLICATE KEY UPDATE id=$plan.id
                """), user.companyId(), ownerId, user.companyId(), ownerId, date, user.id(), user.id());
        Long id = db.query(frequency.sql("""
                SELECT id FROM $plan WHERE company_id=? AND owner_user_id=? AND $date=?
                    AND deleted_at IS NULL FOR UPDATE
                """), rs -> rs.next() ? rs.getLong(1) : null, user.companyId(), ownerId, date);
        if (id == null) throw new ManagementException(HttpStatus.CONFLICT, "当前周期的计划已删除");
        return id;
    }

    private Map<String, Object> lockEditablePlanItem(PlanPeriod frequency, ManagementUser user, long id) {
        var item = lockPlanItem(frequency, user, id);
        requireEditablePlanItem(frequency, user, item);
        return item;
    }

    private Map<String, Object> lockPlanItem(PlanPeriod frequency, ManagementUser user, long id) {
        LocalDate currentStart = frequency.start(LocalDate.now(clock));
        var args = new java.util.ArrayList<>(planItemDisplayDateArgs(frequency, currentStart));
        args.add(user.companyId());
        args.add(id);
        String sql = """
                SELECT source.id AS planId, source.owner_user_id AS ownerId, source.$date AS planDate,
                    i.version, i.customer_id AS customerId, i.collaborator_user_id AS collaboratorId, i.assignee_user_id AS assigneeId,
                """ + PLAN_ITEM_DISPLAY_DATE + " AS displayDate "
                + PLAN_ITEM_SOURCE + PLAN_ITEM_CARRYOVER_POLICY
                + " WHERE policy.id=" + frequency.policyId + " AND i.company_id=? AND i.id=? AND i.deleted_at IS NULL AND "
                + planItemScope(user) + " FOR UPDATE OF i, source";
        var item = db.query(frequency.sql(sql), rs -> {
            if (!rs.next()) return null;
            var row = new java.util.HashMap<String, Object>();
            row.put("version", rs.getInt("version"));
            row.put("planId", rs.getLong("planId"));
            row.put("ownerId", rs.getLong("ownerId"));
            row.put("planDate", rs.getObject("planDate", LocalDate.class));
            row.put("displayDate", rs.getObject("displayDate", LocalDate.class));
            row.put("customerId", rs.getObject("customerId", Long.class));
            row.put("collaboratorId", rs.getObject("collaboratorId", Long.class));
            row.put("assigneeId", rs.getObject("assigneeId", Long.class));
            return row;
        }, args.toArray());
        if (item == null) throw dailyItemMissing();
        return item;
    }

    private void requireEditablePlanItem(PlanPeriod frequency, ManagementUser user, Map<String, Object> item) {
        if (((Long) item.get("ownerId")) != user.id()) {
            throw new ManagementException(HttpStatus.FORBIDDEN,
                    item.get("assigneeId") == null ? "仅计划归属人可以修改计划项" : "仅指派人可以修改计划项");
        }
        if (((LocalDate) item.get("displayDate")).isBefore(frequency.start(LocalDate.now(clock)))) {
            throw new ManagementException(HttpStatus.CONFLICT, "历史计划项只能查看");
        }
    }

    private DailyItemValues dailyItemValues(ManagementUser user, DailyPlanItemInput input, Map<String, Object> existing) {
        String name = required(input.name(), "计划名称");
        if (name.length() > 120) throw new ManagementException(HttpStatus.BAD_REQUEST, "计划名称不能超过120个字符");
        String priority = trim(input.priority());
        if (priority != null && !DAILY_PLAN_PRIORITIES.contains(priority)) {
            throw new ManagementException(HttpStatus.BAD_REQUEST, "请选择有效的计划级别");
        }
        String remark = trim(input.remark());
        if (remark != null && remark.length() > 1000) {
            throw new ManagementException(HttpStatus.BAD_REQUEST, "备注不能超过1000个字符");
        }
        Long customer = input.customerId();
        if (customer != null && (existing == null || !Objects.equals(customer, existing.get("customerId")))) {
            ensureCustomerVisible(user, customer);
            Long owner = db.queryForObject("SELECT owner_user_id FROM crm_customer WHERE company_id=? AND id=? AND deleted_at IS NULL",
                    Long.class, user.companyId(), customer);
            if (!Objects.equals(owner, user.id())) throw new ManagementException(HttpStatus.FORBIDDEN, "计划只能关联自己负责的客户");
        }
        Long collaborator = input.collaboratorUserId();
        if (existing == null || !Objects.equals(collaborator, existing.get("collaboratorId"))) {
            validatedPlanCollaborator(user, collaborator);
        }
        Long assignee = input.assigneeUserId();
        if (Boolean.TRUE.equals(input.assignmentEnabled()) && assignee == null) {
            throw new ManagementException(HttpStatus.BAD_REQUEST, "请选择被指派员工");
        }
        if (Boolean.FALSE.equals(input.assignmentEnabled())) assignee = null;
        if (input.assignmentEnabled() == null && assignee == null && existing != null) {
            assignee = (Long) existing.get("assigneeId");
        }
        if (assignee != null && (existing == null || !Objects.equals(assignee, existing.get("assigneeId")))) {
            if (dailyPlanAssignees(user, assignee).isEmpty()) {
                throw new ManagementException(HttpStatus.FORBIDDEN, "只能指派给所负责组织内具有计划查看权限的在职员工");
            }
        }
        String html = input.contentHtml() == null ? "" : sanitize(input.contentHtml());
        return new DailyItemValues(name, priority, html, html.replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim(),
                customer, collaborator, assignee, remark);
    }

    private void touchPlanItemHeader(PlanPeriod frequency, ManagementUser user, long planId) {
        db.update(frequency.sql("UPDATE $plan SET updated_by=?,version=version+1 WHERE company_id=? AND id=?"),
                user.id(), user.companyId(), planId);
    }

    private ManagementException dailyItemMissing() {
        return new ManagementException(HttpStatus.NOT_FOUND, "计划项不存在或无权查看");
    }

    private ManagementException dailyItemConflict() {
        return new ManagementException(HttpStatus.CONFLICT, "计划项已更新，请返回详情刷新后再操作");
    }

    public record DailyPlanItemInput(String name, String priority, String contentHtml, Long customerId,
                                     Long collaboratorUserId, String remark, Integer version, Long assigneeUserId,
                                     Boolean assignmentEnabled, LocalDate planDate) {
        public DailyPlanItemInput(String name, String priority, String contentHtml, Long customerId, Long collaboratorUserId,
                                  String remark, Integer version, Long assigneeUserId, Boolean assignmentEnabled) {
            this(name, priority, contentHtml, customerId, collaboratorUserId, remark, version, assigneeUserId, assignmentEnabled, null);
        }
    }
    private record DailyItemValues(String name, String priority, String html, String text, Long customerId,
                                   Long collaboratorId, Long assigneeId, String remark) {}
    public List<Map<String,Object>> dailyPlanDraftItems(ManagementUser u) {
        // 先定位目标日期之前最近的一条每日计划，再只带出该计划的未完成项；中间空档或请假不会改变来源计划。
        access(u,"crm:plan:create"); LocalDate today=LocalDate.now(BUSINESS_ZONE);
        return db.queryForList("SELECT i.content_html contentHtml,CASE WHEN c.id IS NOT NULL AND c.owner_user_id=? THEN i.customer_id ELSE NULL END customerId,i.collaborator_user_id collaboratorUserId,collab.display_name collaboratorName,i.remark FROM crm_daily_plan p JOIN crm_daily_plan_item i ON i.daily_plan_id=p.id AND i.company_id=p.company_id AND i.deleted_at IS NULL AND i.assignee_user_id IS NULL LEFT JOIN crm_customer c ON c.company_id=i.company_id AND c.id=i.customer_id AND c.deleted_at IS NULL LEFT JOIN sys_user collab ON collab.id=i.collaborator_user_id WHERE p.company_id=? AND p.owner_user_id=? AND p.plan_date=(SELECT previous.plan_date FROM crm_daily_plan previous WHERE previous.company_id=? AND previous.owner_user_id=? AND previous.plan_date<? AND previous.deleted_at IS NULL ORDER BY previous.plan_date DESC,previous.id DESC LIMIT 1) AND p.deleted_at IS NULL AND i.is_completed=0 ORDER BY i.sort_order,i.id",u.id(),u.companyId(),u.id(),u.companyId(),u.id(),today);
    }
    @Transactional public long createPlan(ManagementUser u,PlanInput in) {
        access(u,"crm:plan:create"); LocalDate today=LocalDate.now(BUSINESS_ZONE);
        Long existing=db.query("SELECT id FROM crm_daily_plan WHERE company_id=? AND owner_user_id=? AND plan_date=? AND deleted_at IS NULL",rs->rs.next()?rs.getLong(1):null,u.companyId(),u.id(),today);
        // 并发或重复点击不得将已有日计划项目静默覆盖；客户端应打开既有记录进入编辑。
        if(existing!=null)throw new ManagementException(HttpStatus.CONFLICT,"今天已存在每日计划，请在列表中编辑");
        // 用岗位关系主键作稳定回退顺序，兼容已运行环境中尚未带 is_primary 字段的旧表结构。
        long id=insert("INSERT INTO crm_daily_plan(company_id,owner_user_id,owner_org_id,plan_date,created_by,updated_by) VALUES(?,?,(SELECT p.org_unit_id FROM sys_user_position up JOIN sys_position p ON p.id=up.position_id WHERE up.company_id=? AND up.user_id=? AND up.status='ENABLED' AND up.deleted_at IS NULL ORDER BY up.id LIMIT 1),?,?,?)",u.companyId(),u.id(),u.companyId(),u.id(),today,u.id(),u.id());
        replaceItems(u,id,in.items()); return id;
    }
    @Transactional public void updatePlan(ManagementUser u,long id,PlanInput in) { access(u,"crm:plan:edit"); ensurePlanEditable(u,id); replaceItems(u,id,in.items()); }
    @Transactional public void deletePlan(ManagementUser u,long id) { access(u,"crm:plan:delete"); ensurePlanEditable(u,id);Map<String,Object> plan=db.queryForMap("SELECT owner_user_id,plan_date FROM crm_daily_plan WHERE company_id=? AND id=? FOR UPDATE",u.companyId(),id);if(!db.queryForList("SELECT 1 FROM crm_daily_plan_item i JOIN crm_daily_plan source ON source.id=i.daily_plan_id AND source.company_id=i.company_id WHERE i.company_id=? AND i.collaborator_user_id=? AND i.deleted_at IS NULL AND source.plan_date=? AND source.owner_user_id<>? AND source.deleted_at IS NULL LIMIT 1",u.companyId(),plan.get("owner_user_id"),plan.get("plan_date"),plan.get("owner_user_id")).isEmpty())throw new ManagementException(HttpStatus.CONFLICT,"当日计划包含他人分配的协作项，不能删除");if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM crm_daily_plan_item WHERE company_id=? AND daily_plan_id=?
                    AND assignee_user_id IS NOT NULL AND deleted_at IS NULL)
                """, Boolean.class, u.companyId(), id))) {
            throw new ManagementException(HttpStatus.CONFLICT, "当日计划含有已指派的计划项，请逐条处理");
        }
        db.update("DELETE FROM crm_daily_plan_item WHERE company_id=? AND daily_plan_id=?",u.companyId(),id); db.update("DELETE FROM crm_daily_plan WHERE company_id=? AND id=?",u.companyId(),id); }
    @Transactional
    public void completeItem(ManagementUser user, long itemId, boolean complete) {
        completePlanItem(PlanPeriod.DAILY, user, itemId, complete);
    }

    @Transactional
    public void completePlanItem(PlanPeriod frequency, ManagementUser user, long itemId, boolean complete) {
        completePlanItem(frequency, user, itemId, complete, null);
    }

    @Transactional
    public void completePlanItem(PlanPeriod frequency, ManagementUser user, long itemId, boolean complete, Integer expectedVersion) {
        if (user.companyId() == null) throw new ManagementException(HttpStatus.FORBIDDEN, "账号未关联公司");
        var item = lockPlanItem(frequency, user, itemId);
        if (expectedVersion != null && !expectedVersion.equals(item.get("version"))) {
            throw new ManagementException(HttpStatus.CONFLICT, "计划已变化，请重新核对");
        }
        Long assignee = (Long) item.get("assigneeId");
        if (assignee == null) {
            access(user, "crm:plan:complete");
            requireEditablePlanItem(frequency, user, item);
        } else {
            access(user, "crm:plan:view");
            if (assignee != user.id() && ((Long) item.get("ownerId")) != user.id()) {
                throw new ManagementException(HttpStatus.FORBIDDEN, "仅指派人和被指派人可以更新完成状态");
            }
        }
        db.update(frequency.sql("""
                UPDATE $item SET is_completed=?,completed_at=?,completed_by=?,version=version+1
                WHERE company_id=? AND id=? AND is_completed<>?
                """), complete, complete ? LocalDateTime.now(clock) : null,
                complete ? user.id() : null, user.companyId(), itemId, complete);
    }

    /** 每周计划以周一作为周期锚点，其他权限范围与每日计划保持一致。 */
    public Map<String,Object> weeklyPlans(ManagementUser u,int year,int month,int page,int pageSize,Long ownerUserId) {
        access(u,"crm:plan:view"); page=Math.max(page,1); pageSize=Math.min(Math.max(pageSize,1),100); LocalDate from=LocalDate.of(year,month,1),to=from.plusMonths(1); String scope=planScope(u); String ownerFilter=ownerUserId==null?"":" AND p.owner_user_id=?";
        List<Object> args=new java.util.ArrayList<>(List.of(u.companyId(),to,from)); if(ownerUserId!=null)args.add(ownerUserId); args.add(pageSize); args.add((page-1)*pageSize);
        List<Map<String,Object>> rows=db.queryForList("""
          SELECT p.id,DATE_FORMAT(p.week_start,'%%Y-%%m-%%d') weekStart,DATE_FORMAT(DATE_ADD(p.week_start,INTERVAL 6 DAY),'%%Y-%%m-%%d') weekEnd,
            p.owner_user_id ownerUserId,u.display_name ownerName,
            CASE WHEN u.status <> 'ENABLED' OR u.deleted_at IS NOT NULL OR uc.status <> 'ENABLED' OR uc.deleted_at IS NOT NULL THEN 'DEPARTED' ELSE 'ACTIVE' END ownerStatus,
            COUNT(i.id) planCount,SUM(CASE WHEN i.id IS NOT NULL AND i.is_completed=0 AND DATE_ADD(p.week_start,INTERVAL 6 DAY)<CURDATE() THEN 1 ELSE 0 END) delayedCount,
            CASE WHEN COUNT(i.id)=0 THEN 0 ELSE ROUND(SUM(i.is_completed=1)*100/COUNT(i.id),1) END completionRate,
            COUNT(DISTINCT i.customer_id) associatedCustomerCount,p.version
          FROM crm_weekly_plan p LEFT JOIN sys_user u ON u.id=p.owner_user_id
          LEFT JOIN sys_user_company uc ON uc.user_id=p.owner_user_id AND uc.company_id=p.company_id
          LEFT JOIN crm_weekly_plan_item i ON i.company_id=p.company_id AND i.deleted_at IS NULL AND
            (i.weekly_plan_id=p.id OR (i.collaborator_user_id=p.owner_user_id AND EXISTS(
              SELECT 1 FROM crm_weekly_plan source WHERE source.company_id=p.company_id AND source.id=i.weekly_plan_id
                AND source.week_start=p.week_start AND source.owner_user_id<>p.owner_user_id AND source.deleted_at IS NULL)))
          WHERE p.company_id=? AND p.week_start<? AND DATE_ADD(p.week_start,INTERVAL 6 DAY)>=? AND p.deleted_at IS NULL AND %s%s
          GROUP BY p.id,p.week_start,p.owner_user_id,u.display_name,u.status,u.deleted_at,uc.status,uc.deleted_at,p.version ORDER BY p.week_start DESC,u.display_name LIMIT ? OFFSET ?
          """.formatted(scope,ownerFilter),args.toArray());
        long total=countWeeklyPlans(u,scope,ownerUserId,to,from);
        return Map.of("data",rows,"total",total,"page",page,"pageSize",pageSize);
    }
    public Map<String,Object> weeklyPlan(ManagementUser u,long id) {
        access(u,"crm:plan:view"); ensureWeeklyPlanVisible(u,id);
        Map<String,Object> head=db.queryForMap("SELECT p.id,DATE_FORMAT(p.week_start,'%Y-%m-%d') weekStart,DATE_FORMAT(DATE_ADD(p.week_start,INTERVAL 6 DAY),'%Y-%m-%d') weekEnd,p.owner_user_id ownerUserId,usr.display_name ownerName,CASE WHEN usr.status <> 'ENABLED' OR usr.deleted_at IS NOT NULL OR uc.status <> 'ENABLED' OR uc.deleted_at IS NOT NULL THEN 'DEPARTED' ELSE 'ACTIVE' END ownerStatus,p.version FROM crm_weekly_plan p LEFT JOIN sys_user usr ON usr.id=p.owner_user_id LEFT JOIN sys_user_company uc ON uc.user_id=p.owner_user_id AND uc.company_id=p.company_id WHERE p.company_id=? AND p.id=? AND p.deleted_at IS NULL",u.companyId(),id);
        long ownerId=((Number)head.get("ownerUserId")).longValue();
        String weekStart=(String)head.get("weekStart");
        head.put("items",db.queryForList("SELECT i.id,i.content_html contentHtml,i.content_text contentText,i.customer_id customerId,i.collaborator_user_id collaboratorUserId,collab.display_name collaboratorName,source_owner.display_name sourceOwnerName,i.remark,i.is_completed isCompleted,i.version,i.sort_order sortOrder,CASE WHEN source.owner_user_id=? AND i.weekly_plan_id=? THEN TRUE ELSE FALSE END editable FROM crm_weekly_plan_item i JOIN crm_weekly_plan source ON source.id=i.weekly_plan_id AND source.company_id=i.company_id AND source.deleted_at IS NULL LEFT JOIN sys_user collab ON collab.id=i.collaborator_user_id LEFT JOIN sys_user source_owner ON source_owner.id=source.owner_user_id WHERE i.company_id=? AND i.deleted_at IS NULL AND (i.weekly_plan_id=? OR (i.collaborator_user_id=? AND source.week_start=? AND source.owner_user_id<>?)) ORDER BY CASE WHEN i.weekly_plan_id=? THEN 0 ELSE 1 END,i.sort_order,i.id",u.id(),id,u.companyId(),id,ownerId,weekStart,ownerId,id)); return head;
    }
    public List<Map<String,Object>> weeklyPlanDraftItems(ManagementUser u) {
        // 先定位目标周期之前最近的一条每周计划，再只带出该计划的未完成项；不按上一周强制匹配。
        access(u,"crm:plan:create"); LocalDate monday=LocalDate.now(clock).with(java.time.DayOfWeek.MONDAY);
        return db.queryForList("SELECT i.content_html contentHtml,CASE WHEN c.id IS NOT NULL AND c.owner_user_id=? THEN i.customer_id ELSE NULL END customerId,i.collaborator_user_id collaboratorUserId,collab.display_name collaboratorName,i.remark FROM crm_weekly_plan p JOIN crm_weekly_plan_item i ON i.weekly_plan_id=p.id AND i.company_id=p.company_id AND i.deleted_at IS NULL LEFT JOIN crm_customer c ON c.company_id=i.company_id AND c.id=i.customer_id AND c.deleted_at IS NULL LEFT JOIN sys_user collab ON collab.id=i.collaborator_user_id WHERE p.company_id=? AND p.owner_user_id=? AND p.week_start=(SELECT previous.week_start FROM crm_weekly_plan previous WHERE previous.company_id=? AND previous.owner_user_id=? AND previous.week_start<? AND previous.deleted_at IS NULL ORDER BY previous.week_start DESC,previous.id DESC LIMIT 1) AND p.deleted_at IS NULL AND i.is_completed=0 AND i.plan_name IS NULL AND i.assignee_user_id IS NULL ORDER BY i.sort_order,i.id",u.id(),u.companyId(),u.id(),u.companyId(),u.id(),monday);
    }
    @Transactional public long createWeeklyPlan(ManagementUser u,PlanInput in) {
        access(u,"crm:plan:create"); LocalDate today=LocalDate.now(clock); LocalDate monday=today.with(java.time.DayOfWeek.MONDAY);
        Long existing=db.query("SELECT id FROM crm_weekly_plan WHERE company_id=? AND owner_user_id=? AND week_start=? AND deleted_at IS NULL",rs->rs.next()?rs.getLong(1):null,u.companyId(),u.id(),monday);
        if(existing!=null)throw new ManagementException(HttpStatus.CONFLICT,"本周已存在每周计划，请在列表中编辑");
        long id=insert("INSERT INTO crm_weekly_plan(company_id,owner_user_id,owner_org_id,week_start,created_by,updated_by) VALUES(?,?,(SELECT p.org_unit_id FROM sys_user_position up JOIN sys_position p ON p.id=up.position_id WHERE up.company_id=? AND up.user_id=? AND up.status='ENABLED' AND up.deleted_at IS NULL ORDER BY up.id LIMIT 1),?,?,?)",u.companyId(),u.id(),u.companyId(),u.id(),monday,u.id(),u.id());
        replaceWeeklyItems(u,id,in.items()); return id;
    }
    @Transactional
    public void updateWeeklyPlan(ManagementUser user, long id, PlanInput input) {
        access(user, "crm:plan:edit");
        lockLegacyWeeklyPlan(user, id);
        replaceWeeklyItems(user, id, input.items());
    }

    @Transactional
    public void deleteWeeklyPlan(ManagementUser user, long id) {
        access(user, "crm:plan:delete");
        var plan = lockLegacyWeeklyPlan(user, id);
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM crm_weekly_plan_item i
                    JOIN crm_weekly_plan source ON source.id=i.weekly_plan_id AND source.company_id=i.company_id
                    WHERE i.company_id=? AND i.collaborator_user_id=? AND i.deleted_at IS NULL
                        AND source.week_start=? AND source.owner_user_id<>? AND source.deleted_at IS NULL)
                """, Boolean.class, user.companyId(), user.id(), plan.get("week_start"), user.id()))) {
            throw new ManagementException(HttpStatus.CONFLICT, "本周计划包含他人分配的协作项，不能删除");
        }
        db.update("DELETE FROM crm_weekly_plan_item WHERE company_id=? AND weekly_plan_id=?", user.companyId(), id);
        db.update("DELETE FROM crm_weekly_plan WHERE company_id=? AND id=?", user.companyId(), id);
    }

    private Map<String, Object> lockLegacyWeeklyPlan(ManagementUser user, long id) {
        ensureWeeklyPlanEditable(user, id);
        var plan = db.queryForMap("""
                SELECT week_start FROM crm_weekly_plan
                WHERE company_id=? AND id=? AND deleted_at IS NULL FOR UPDATE
                """, user.companyId(), id);
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM crm_weekly_plan_item WHERE company_id=? AND weekly_plan_id=?
                    AND deleted_at IS NULL AND (plan_name IS NOT NULL OR assignee_user_id IS NOT NULL))
                """, Boolean.class, user.companyId(), id))) {
            throw new ManagementException(HttpStatus.CONFLICT, "请在新版每周计划列表中逐条处理计划项");
        }
        return plan;
    }

    private void replaceWeeklyItems(ManagementUser u,long planId,List<PlanItem> items) {
        if(items==null)items=List.of(); List<Long> retained=items.stream().filter(item->item.contentHtml()!=null&&!item.contentHtml().isBlank()).map(PlanItem::id).filter(java.util.Objects::nonNull).distinct().toList();
        if(retained.isEmpty())db.update("UPDATE crm_weekly_plan_item SET deleted_at=NOW() WHERE company_id=? AND weekly_plan_id=? AND deleted_at IS NULL",u.companyId(),planId);
        else db.update("UPDATE crm_weekly_plan_item SET deleted_at=NOW() WHERE company_id=? AND weekly_plan_id=? AND deleted_at IS NULL AND id NOT IN ("+String.join(",",retained.stream().map(x->"?").toList())+")",concat(new Object[]{u.companyId(),planId},retained.toArray()));
        LocalDate weekStart=db.queryForObject("SELECT week_start FROM crm_weekly_plan WHERE company_id=? AND id=?",LocalDate.class,u.companyId(),planId);
        int order=0; for(PlanItem item:items){if(item.contentHtml()==null||item.contentHtml().isBlank())continue; Long customer=item.customerId(); if(customer!=null){ensureCustomerVisible(u,customer);Long owner=db.queryForObject("SELECT owner_user_id FROM crm_customer WHERE company_id=? AND id=? AND deleted_at IS NULL",Long.class,u.companyId(),customer);if(owner!=u.id())throw new ManagementException(HttpStatus.FORBIDDEN,"计划只能关联自己负责的客户");}Long collaborator=validatedPlanCollaborator(u,item.collaboratorUserId());String safe=sanitize(item.contentHtml());String text=safe.replaceAll("<[^>]*>"," ").replaceAll("\\s+"," ").trim();
            if(item.id()!=null){int changed=db.update("UPDATE crm_weekly_plan_item SET content_html=?,content_text=?,customer_id=?,collaborator_user_id=?,remark=?,sort_order=?,version=version+1 WHERE company_id=? AND weekly_plan_id=? AND id=? AND deleted_at IS NULL",safe,text,customer,collaborator,trim(item.remark()),order++,u.companyId(),planId,item.id());if(changed!=1)throw new ManagementException(HttpStatus.BAD_REQUEST,"计划项无效或已被移除");}
            else insert("INSERT INTO crm_weekly_plan_item(company_id,weekly_plan_id,content_html,content_text,customer_id,collaborator_user_id,remark,sort_order,created_by) VALUES(?,?,?,?,?,?,?,?,?)",u.companyId(),planId,safe,text,customer,collaborator,trim(item.remark()),order++,u.id());
            if(collaborator!=null)ensureWeeklyPlanForCollaborator(u,collaborator,weekStart,new java.util.HashSet<>());
        } db.update("UPDATE crm_weekly_plan SET updated_by=?,version=version+1 WHERE company_id=? AND id=?",u.id(),u.companyId(),planId);
    }
    private long countPlans(ManagementUser u,String scope,String dateCondition,Long ownerUserId,LocalDate from,LocalDate to){
        String ownerFilter=ownerUserId==null?"":" AND p.owner_user_id=?";
        List<Object> args=new java.util.ArrayList<>(List.of(u.companyId(),from,to)); if(ownerUserId!=null)args.add(ownerUserId);
        Long total=db.queryForObject(("SELECT COUNT(*) FROM crm_daily_plan p WHERE p.company_id=? AND "+dateCondition+" AND p.deleted_at IS NULL AND "+scope+ownerFilter),Long.class,args.toArray());
        return total==null?0:total;
    }
    private long countWeeklyPlans(ManagementUser u,String scope,Long ownerUserId,LocalDate to,LocalDate from){
        String ownerFilter=ownerUserId==null?"":" AND p.owner_user_id=?";
        List<Object> args=new java.util.ArrayList<>(List.of(u.companyId(),to,from)); if(ownerUserId!=null)args.add(ownerUserId);
        Long total=db.queryForObject(("SELECT COUNT(*) FROM crm_weekly_plan p WHERE p.company_id=? AND p.week_start<? AND DATE_ADD(p.week_start,INTERVAL 6 DAY)>=? AND p.deleted_at IS NULL AND "+scope+ownerFilter),Long.class,args.toArray());
        return total==null?0:total;
    }
    private void ensureWeeklyPlanVisible(ManagementUser u,long id){if(db.queryForList("SELECT p.id FROM crm_weekly_plan p WHERE p.company_id=? AND p.id=? AND p.deleted_at IS NULL AND "+planScope(u),u.companyId(),id).isEmpty())throw new ManagementException(HttpStatus.NOT_FOUND,"每周计划不存在或无权查看");}
    private void ensureWeeklyPlanEditable(ManagementUser u,long id){ensureWeeklyPlanVisible(u,id);Map<String,Object> plan=db.queryForMap("SELECT owner_user_id,week_start FROM crm_weekly_plan WHERE company_id=? AND id=?",u.companyId(),id);if(((Number)plan.get("owner_user_id")).longValue()!=u.id())throw new ManagementException(HttpStatus.FORBIDDEN,"仅计划归属人可以编辑或删除计划");if(((java.sql.Date)plan.get("week_start")).toLocalDate().plusDays(6).isBefore(LocalDate.now(clock)))throw new ManagementException(HttpStatus.CONFLICT,"已过期的每周计划只能查看，不能编辑");}

    private void replaceItems(ManagementUser u,long planId,List<PlanItem> items) {
        if(items==null)items=List.of();
        var namedItems = Set.copyOf(db.queryForList("""
                SELECT id FROM crm_daily_plan_item WHERE company_id=? AND daily_plan_id=?
                    AND deleted_at IS NULL AND assignee_user_id IS NULL AND plan_name IS NOT NULL
                """, Long.class, u.companyId(), planId));
        // 旧版整日表单仍可提交，新版按名称录入的计划允许没有正文。
        var submitted = items.stream().filter(item ->
                trim(item.contentHtml()) != null || (item.id() != null && namedItems.contains(item.id()))).toList();
        // 只软删除本次提交中被移除的项目，保留仍存在项目的 ID 与完成状态。
        List<Long> retained=submitted.stream().map(PlanItem::id).filter(Objects::nonNull).distinct().toList();
        if(retained.isEmpty())db.update("UPDATE crm_daily_plan_item SET deleted_at=NOW() WHERE company_id=? AND daily_plan_id=? AND deleted_at IS NULL AND assignee_user_id IS NULL",u.companyId(),planId);
        else db.update("UPDATE crm_daily_plan_item SET deleted_at=NOW() WHERE company_id=? AND daily_plan_id=? AND deleted_at IS NULL AND assignee_user_id IS NULL AND id NOT IN ("+String.join(",",retained.stream().map(x->"?").toList())+")",concat(new Object[]{u.companyId(),planId},retained.toArray()));
        LocalDate planDate=db.queryForObject("SELECT plan_date FROM crm_daily_plan WHERE company_id=? AND id=?",LocalDate.class,u.companyId(),planId);
        int order=0;
        for(PlanItem item:submitted){
            Long customer=item.customerId(); if(customer!=null){ensureCustomerVisible(u,customer); Long owner=db.queryForObject("SELECT owner_user_id FROM crm_customer WHERE company_id=? AND id=? AND deleted_at IS NULL",Long.class,u.companyId(),customer); if(owner!=u.id())throw new ManagementException(HttpStatus.FORBIDDEN,"计划只能关联自己负责的客户");}
            Long collaborator=validatedPlanCollaborator(u,item.collaboratorUserId());
            String safe=item.contentHtml()==null?"":sanitize(item.contentHtml());String text=safe.replaceAll("<[^>]*>"," ").replaceAll("\\s+"," ").trim();
            if(item.id()!=null){
                int changed=db.update("UPDATE crm_daily_plan_item SET content_html=?,content_text=?,customer_id=?,collaborator_user_id=?,remark=?,sort_order=?,version=version+1 WHERE company_id=? AND daily_plan_id=? AND id=? AND deleted_at IS NULL AND assignee_user_id IS NULL",safe,text,customer,collaborator,trim(item.remark()),order++,u.companyId(),planId,item.id());
                if(changed!=1)throw new ManagementException(HttpStatus.BAD_REQUEST,"计划项无效或已被移除");
            }else insert("INSERT INTO crm_daily_plan_item(company_id,daily_plan_id,content_html,content_text,customer_id,collaborator_user_id,remark,sort_order,created_by) VALUES(?,?,?,?,?,?,?,?,?)",u.companyId(),planId,safe,text,customer,collaborator,trim(item.remark()),order++,u.id());
            if(collaborator!=null)ensureDailyPlanForCollaborator(u,collaborator,planDate,new java.util.HashSet<>());
        }
        db.update("UPDATE crm_daily_plan SET updated_by=?,version=version+1 WHERE company_id=? AND id=?",u.id(),u.companyId(),planId);
    }
    private Long validatedPlanCollaborator(ManagementUser u,Long userId){
        if(userId==null)return null;
        if(userId==u.id())throw new ManagementException(HttpStatus.BAD_REQUEST,"协作人不能是计划归属人本人");
        if(db.queryForList("SELECT 1 FROM sys_user us JOIN sys_user_company uc ON uc.user_id=us.id WHERE us.id=? AND us.status='ENABLED' AND us.deleted_at IS NULL AND uc.company_id=? AND uc.status='ENABLED' AND (uc.is_company_admin=1 OR EXISTS(SELECT 1 FROM sys_permission pm WHERE pm.permission_code='crm:plan:view' AND pm.status='ENABLED' AND pm.deleted_at IS NULL AND (EXISTS(SELECT 1 FROM sys_user_position up JOIN sys_position_permission pp ON pp.position_id=up.position_id AND pp.company_id=up.company_id WHERE up.company_id=uc.company_id AND up.user_id=us.id AND up.status='ENABLED' AND up.deleted_at IS NULL AND pp.permission_id=pm.id) OR EXISTS(SELECT 1 FROM sys_user_permission direct WHERE direct.company_id=uc.company_id AND direct.user_id=us.id AND direct.permission_id=pm.id))))",userId,u.companyId()).isEmpty())throw new ManagementException(HttpStatus.BAD_REQUEST,"协作人必须是本公司已启用且具备计划管理权限的用户");
        return userId;
    }
    private long ensureDailyPlanForCollaborator(ManagementUser operator,long ownerUserId,LocalDate date,java.util.Set<String> creating){
        Long existing=db.query("SELECT id FROM crm_daily_plan WHERE company_id=? AND owner_user_id=? AND plan_date=? AND deleted_at IS NULL",rs->rs.next()?rs.getLong(1):null,operator.companyId(),ownerUserId,date);
        if(existing!=null)return existing;
        String key="D:"+ownerUserId+":"+date;
        if(!creating.add(key))throw new ManagementException(HttpStatus.CONFLICT,"计划协作关系存在循环，无法自动创建计划");
        long planId=insert("INSERT INTO crm_daily_plan(company_id,owner_user_id,owner_org_id,plan_date,created_by,updated_by) VALUES(?,?,(SELECT p.org_unit_id FROM sys_user_position up JOIN sys_position p ON p.id=up.position_id WHERE up.company_id=? AND up.user_id=? AND up.status='ENABLED' AND up.deleted_at IS NULL ORDER BY up.id LIMIT 1),?,?,?)",operator.companyId(),ownerUserId,operator.companyId(),ownerUserId,date,operator.id(),operator.id());
        Long previous=db.query("SELECT id FROM crm_daily_plan WHERE company_id=? AND owner_user_id=? AND plan_date<? AND deleted_at IS NULL ORDER BY plan_date DESC,id DESC LIMIT 1",rs->rs.next()?rs.getLong(1):null,operator.companyId(),ownerUserId,date);
        if(previous!=null){
            db.update("INSERT INTO crm_daily_plan_item(company_id,daily_plan_id,plan_name,priority,content_html,content_text,customer_id,collaborator_user_id,remark,is_completed,sort_order,created_by) SELECT company_id,?,plan_name,priority,content_html,content_text,customer_id,collaborator_user_id,remark,0,sort_order,? FROM crm_daily_plan_item WHERE company_id=? AND daily_plan_id=? AND deleted_at IS NULL AND assignee_user_id IS NULL AND is_completed=0",planId,operator.id(),operator.companyId(),previous);
            for(Long collaborator:db.queryForList("SELECT DISTINCT collaborator_user_id FROM crm_daily_plan_item WHERE company_id=? AND daily_plan_id=? AND collaborator_user_id IS NOT NULL AND deleted_at IS NULL",Long.class,operator.companyId(),planId))ensureDailyPlanForCollaborator(operator,collaborator,date,creating);
        }
        creating.remove(key);
        return planId;
    }
    private long ensureWeeklyPlanForCollaborator(ManagementUser operator,long ownerUserId,LocalDate weekStart,java.util.Set<String> creating){
        Long existing=db.query("SELECT id FROM crm_weekly_plan WHERE company_id=? AND owner_user_id=? AND week_start=? AND deleted_at IS NULL",rs->rs.next()?rs.getLong(1):null,operator.companyId(),ownerUserId,weekStart);
        if(existing!=null)return existing;
        String key="W:"+ownerUserId+":"+weekStart;
        if(!creating.add(key))throw new ManagementException(HttpStatus.CONFLICT,"计划协作关系存在循环，无法自动创建计划");
        long planId=insert("INSERT INTO crm_weekly_plan(company_id,owner_user_id,owner_org_id,week_start,created_by,updated_by) VALUES(?,?,(SELECT p.org_unit_id FROM sys_user_position up JOIN sys_position p ON p.id=up.position_id WHERE up.company_id=? AND up.user_id=? AND up.status='ENABLED' AND up.deleted_at IS NULL ORDER BY up.id LIMIT 1),?,?,?)",operator.companyId(),ownerUserId,operator.companyId(),ownerUserId,weekStart,operator.id(),operator.id());
        Long previous=db.query("SELECT id FROM crm_weekly_plan WHERE company_id=? AND owner_user_id=? AND week_start<? AND deleted_at IS NULL ORDER BY week_start DESC,id DESC LIMIT 1",rs->rs.next()?rs.getLong(1):null,operator.companyId(),ownerUserId,weekStart);
        if(previous!=null){
            db.update("INSERT INTO crm_weekly_plan_item(company_id,weekly_plan_id,content_html,content_text,customer_id,collaborator_user_id,remark,is_completed,sort_order,created_by) SELECT company_id,?,content_html,content_text,customer_id,collaborator_user_id,remark,0,sort_order,? FROM crm_weekly_plan_item WHERE company_id=? AND weekly_plan_id=? AND deleted_at IS NULL AND is_completed=0 AND plan_name IS NULL AND assignee_user_id IS NULL",planId,operator.id(),operator.companyId(),previous);
            for(Long collaborator:db.queryForList("SELECT DISTINCT collaborator_user_id FROM crm_weekly_plan_item WHERE company_id=? AND weekly_plan_id=? AND collaborator_user_id IS NOT NULL AND deleted_at IS NULL",Long.class,operator.companyId(),planId))ensureWeeklyPlanForCollaborator(operator,collaborator,weekStart,creating);
        }
        creating.remove(key);
        return planId;
    }
    /**
     * 富文本采用小型 allow-list 净化：移除可执行容器、所有标签属性和非允许标签，
     * 只保留编辑器实际支持的格式节点。属性全部移除意味着链接目标、事件处理器、CSS URL
     * 均不会被保存在 HTML 中；普通文本仍保留为可读内容。
     */
    private String sanitize(String html){
        String safe=html.replaceAll("(?is)<(script|style|iframe|object|svg|math)[^>]*>.*?</\\1\\s*>","");
        java.util.regex.Matcher tags=java.util.regex.Pattern.compile("(?is)<\\s*(/?)\\s*([a-z0-9]+)[^>]*>").matcher(safe);
        StringBuffer out=new StringBuffer();java.util.Set<String> allowed=java.util.Set.of("b","strong","i","em","u","p","br","ul","ol","li","blockquote","a");
        while(tags.find()){String tag=tags.group(2).toLowerCase(java.util.Locale.ROOT);String replacement=allowed.contains(tag)?"<"+tags.group(1)+tag+">":"";tags.appendReplacement(out,java.util.regex.Matcher.quoteReplacement(replacement));}
        tags.appendTail(out);return out.toString();
    }
    private void ensureCustomerVisible(ManagementUser u,long id){if(db.queryForList("SELECT c.id FROM crm_customer c WHERE c.company_id=? AND c.id=? AND c.deleted_at IS NULL AND "+customerScope(u),u.companyId(),id).isEmpty())throw new ManagementException(HttpStatus.NOT_FOUND,"客户不存在或无权查看");}
    private void ensurePlanVisible(ManagementUser u,long id){if(db.queryForList("SELECT p.id FROM crm_daily_plan p WHERE p.company_id=? AND p.id=? AND p.deleted_at IS NULL AND "+planScope(u),u.companyId(),id).isEmpty())throw new ManagementException(HttpStatus.NOT_FOUND,"计划不存在或无权查看");}
    private void ensurePlanEditable(ManagementUser u,long id){ensurePlanVisible(u,id);Map<String,Object> plan=db.queryForMap("SELECT owner_user_id,plan_date FROM crm_daily_plan WHERE company_id=? AND id=?",u.companyId(),id);if(((Number)plan.get("owner_user_id")).longValue()!=u.id())throw new ManagementException(HttpStatus.FORBIDDEN,"仅计划归属人可以编辑或删除计划");if(((java.sql.Date)plan.get("plan_date")).toLocalDate().isBefore(LocalDate.now(BUSINESS_ZONE)))throw new ManagementException(HttpStatus.CONFLICT,"已过期的每日计划只能查看，不能编辑");}
    /**
     * 行级范围直接按当前人的负责组织计算：仅本人及其负责组织树内成员可见。
     * 普通岗位仅能查看本人/协作客户和本人计划；没有使用抽象的通用数据范围枚举。
     */
    private String customerScope(ManagementUser u){
        String own="(c.owner_user_id="+u.id()+" OR EXISTS(SELECT 1 FROM crm_customer_collaborator cc WHERE cc.company_id=c.company_id AND cc.customer_id=c.id AND cc.user_id="+u.id()+" AND cc.deleted_at IS NULL))";
        if(!team(u,"crm:customer:team-view"))return own;
        // 负责人岗位只要仍保留历史关系即可用于定位客户原组织；删除用户会把岗位置为
        // DISABLED，但不删除该关系。查看者自己的负责人关系仍必须是 ENABLED，避免
        // 离任部门负责人继续凭旧岗位查看团队客户。
        return "(c.owner_user_id="+u.id()+" OR EXISTS(SELECT 1 FROM sys_user_position op JOIN sys_position opos ON opos.id=op.position_id JOIN sys_org_unit emporg ON emporg.id=opos.org_unit_id JOIN sys_org_unit mgrorg ON mgrorg.company_id=emporg.company_id AND emporg.org_path LIKE CONCAT(mgrorg.org_path,'%') WHERE op.company_id=c.company_id AND op.user_id=c.owner_user_id AND op.deleted_at IS NULL AND EXISTS(SELECT 1 FROM org_active_manager m WHERE m.company_id=mgrorg.company_id AND m.org_unit_id=mgrorg.id AND m.user_id="+u.id()+")))";
    }
    private String planScope(ManagementUser user) {
        // 负责人范围与计划指派使用同一组织关系，历史计划仍按创建时记录的归属组织查询。
        return "(p.owner_user_id=" + user.id() + """
                 OR EXISTS (
                    SELECT 1 FROM sys_org_unit owner_org
                    JOIN sys_org_unit managed ON managed.company_id=owner_org.company_id
                        AND owner_org.org_path LIKE CONCAT(managed.org_path, '%')
                    WHERE owner_org.company_id=p.company_id AND owner_org.id=p.owner_org_id
                        AND managed.status='ENABLED' AND managed.deleted_at IS NULL AND
                """ + managesPlanOrg(user) + "))";
    }
    private boolean team(ManagementUser u,String permission){return u.permissions().contains("*")||u.roles().contains("COMPANY_ADMIN")||u.permissions().contains(permission);}
    private boolean hasAccess(ManagementUser u, String permission) {
        return u.permissions().contains("*") || u.roles().contains("COMPANY_ADMIN") || u.permissions().contains(permission);
    }
    private void access(ManagementUser u,String p){if(!hasAccess(u,p))throw new ManagementException(HttpStatus.FORBIDDEN,"当前岗位未配置CRM操作权限："+p);if(u.companyId()==null)throw new ManagementException(HttpStatus.FORBIDDEN,"账号未关联公司");}
    private void validateCategory(ManagementUser u,Long categoryId){if(categoryId!=null&&db.queryForList("SELECT id FROM crm_customer_category WHERE company_id=? AND id=? AND deleted_at IS NULL",u.companyId(),categoryId).isEmpty())throw new ManagementException(HttpStatus.BAD_REQUEST,"客户分类不存在");}
    private void validateSource(String source){String value=trim(source);if(value!=null&&!List.of("抖音","小红书","老客户推荐","设计师推荐","材料商推荐","扫楼","其他").contains(value))throw new ManagementException(HttpStatus.BAD_REQUEST,"客户来源渠道无效");}
    private void validateAssignable(ManagementUser u,long user){if(db.queryForList("SELECT 1 FROM sys_user_company uc JOIN sys_user us ON us.id=uc.user_id WHERE uc.company_id=? AND uc.user_id=? AND uc.status='ENABLED' AND us.status='ENABLED' AND us.deleted_at IS NULL",u.companyId(),user).isEmpty())throw new ManagementException(HttpStatus.BAD_REQUEST,"负责人必须是本公司启用用户");if(db.queryForList("SELECT 1 FROM sys_permission p WHERE p.permission_code='crm:customer:view' AND p.status='ENABLED' AND p.deleted_at IS NULL AND (EXISTS(SELECT 1 FROM sys_user_position up JOIN sys_position_permission pp ON pp.position_id=up.position_id AND pp.company_id=up.company_id WHERE up.company_id=? AND up.user_id=? AND up.status='ENABLED' AND up.deleted_at IS NULL AND pp.permission_id=p.id) OR EXISTS(SELECT 1 FROM sys_user_permission uperm WHERE uperm.company_id=? AND uperm.user_id=? AND uperm.permission_id=p.id))",u.companyId(),user,u.companyId(),user).isEmpty())throw new ManagementException(HttpStatus.BAD_REQUEST,"负责人尚未获得CRM权限");}
    private void updateCollaborators(ManagementUser u,long customerId,List<Long> ids){access(u,"crm:customer:collaborator:edit");db.update("UPDATE crm_customer_collaborator SET deleted_at=NOW() WHERE company_id=? AND customer_id=? AND deleted_at IS NULL",u.companyId(),customerId);if(ids==null)return;for(Long id:ids){if(id==null||id==u.id())continue;validateAssignable(u,id);db.update("INSERT INTO crm_customer_collaborator(company_id,customer_id,user_id,created_by) VALUES(?,?,?,?) ON DUPLICATE KEY UPDATE deleted_at=NULL",u.companyId(),customerId,id,u.id());}}
    private String required(String s,String label){if(s==null||s.isBlank())throw new ManagementException(HttpStatus.BAD_REQUEST,label+"不能为空");return s.trim();}
    private String normalizeDateTime(String value){String clean=trim(value);if(clean==null)return null;return clean.replace('T',' ').replaceAll("Z$","");}
    /** JDBC 的 INSERT 使用 GeneratedKeyHolder 读取主键，避免依赖不兼容的 INSERT 返回值语法。 */
    private long insert(String sql,Object... args){var key=new GeneratedKeyHolder();db.update(c->{var ps=c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);for(int i=0;i<args.length;i++)ps.setObject(i+1,args[i]);return ps;},key);if(key.getKey()==null)throw new IllegalStateException("数据库未返回新增记录ID");return key.getKey().longValue();}
    private Object[] concat(Object[] first,Object[] second){Object[] joined=java.util.Arrays.copyOf(first,first.length+second.length);System.arraycopy(second,0,joined,first.length,second.length);return joined;}
    private String trim(String s){return s==null||s.isBlank()?null:s.trim();} private String blankToNull(String s){return trim(s);}
    public record CustomerInput(String customerName,String phone,String address,String source,Long categoryId,Long ownerUserId,List<Long> collaboratorUserIds,String remark,Integer version){}
    public record CategoryInput(String categoryName,Long parentId){}
    public record PlanInput(List<PlanItem> items){} public record PlanItem(Long id,String contentHtml,Long customerId,Long collaboratorUserId,String remark){}
    public record FollowupInput(String occurredAt,String method,String content,String customerFeedback,String quoteSummary,java.math.BigDecimal quoteAmount,String commitment,String nextAction,String nextActionAt){}
}
