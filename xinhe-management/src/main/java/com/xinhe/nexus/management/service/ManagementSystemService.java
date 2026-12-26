package com.xinhe.nexus.management.service;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.auth.UserPhone;
import com.xinhe.nexus.management.auth.PasswordPolicy;
import com.xinhe.nexus.management.service.ManagementDtos.CompanyCreate;
import com.xinhe.nexus.management.service.ManagementDtos.CrossCompanyCreate;
import com.xinhe.nexus.management.service.ManagementDtos.CompanyUpdate;
import com.xinhe.nexus.management.service.ManagementDtos.OrgSave;
import com.xinhe.nexus.management.service.ManagementDtos.PositionPermissions;
import com.xinhe.nexus.management.service.ManagementDtos.PositionSave;
import com.xinhe.nexus.management.service.ManagementDtos.ResetPassword;
import com.xinhe.nexus.management.service.ManagementDtos.UserCreate;
import com.xinhe.nexus.management.service.ManagementDtos.UserPermissions;
import com.xinhe.nexus.management.service.ManagementDtos.UserPosition;
import com.xinhe.nexus.management.service.ManagementDtos.UserUpdate;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ManagementSystemService {
    static final String DEFAULT_USER_PASSWORD = "xinhe123.";
    private static final Pattern CONTACT_PHONE_CHARACTERS = Pattern.compile("^[0-9+()\\- ]+$");

    private final JdbcTemplate jdbcTemplate;
    private final PasswordEncoder passwordEncoder;

    public ManagementSystemService(JdbcTemplate jdbcTemplate, PasswordEncoder passwordEncoder) {
        this.jdbcTemplate = jdbcTemplate;
        this.passwordEncoder = passwordEncoder;
    }

    public List<Map<String, Object>> listCompanies(ManagementUser actor) {
        if (isPlatform(actor)) {
            return jdbcTemplate.queryForList("""
                    SELECT c.id, c.company_code AS companyCode, c.company_name AS companyName,
                           c.channel_level AS channelLevel, c.contact_name AS contactName,
                           c.contact_phone AS contactPhone, c.status, c.auth_version AS authVersion,
                           c.version, r.upstream_company_id AS upstreamCompanyId,
                           up.company_name AS upstreamCompanyName, c.created_at AS createdAt,
                           c.updated_at AS updatedAt
                    FROM sys_company c
                    LEFT JOIN sys_company_relation r ON r.downstream_company_id = c.id
                        AND r.status = 'ENABLED' AND r.deleted_at IS NULL
                    LEFT JOIN sys_company up ON up.id = r.upstream_company_id
                    WHERE c.deleted_at IS NULL
                    ORDER BY c.channel_level, c.company_code
                    """);
        }
        return jdbcTemplate.queryForList("""
                SELECT id, company_code AS companyCode, company_name AS companyName,
                       channel_level AS channelLevel, contact_name AS contactName,
                       contact_phone AS contactPhone, status, auth_version AS authVersion,
                       version, created_at AS createdAt, updated_at AS updatedAt
                FROM sys_company WHERE id = ? AND deleted_at IS NULL
                """, actor.companyId());
    }

    @Transactional
    public Map<String, Object> createCompany(ManagementUser actor, CompanyCreate body) {
        requirePlatform(actor);
        String name = required(body.companyName(), "公司名称");
        String adminPhone = UserPhone.validate(jdbcTemplate, body.administratorPhone(), null);
        int channelLevel = 1;
        if (body.upstreamCompanyId() != null) {
            Integer parentLevel = jdbcTemplate.queryForObject(
                    "SELECT channel_level FROM sys_company WHERE id = ? AND status = 'ENABLED' AND deleted_at IS NULL",
                    Integer.class, body.upstreamCompanyId());
            if (parentLevel == null || parentLevel >= 4) {
                throw badRequest("上级公司的渠道层级无效，渠道关系最多四级");
            }
            channelLevel = parentLevel + 1;
        }
        String pendingCode = "PENDING-" + UUID.randomUUID().toString().substring(0, 8);
        long companyId = insertAndReturnId(
                """
                INSERT INTO sys_company
                    (company_code, company_name, channel_level, contact_name, contact_phone, status, created_by)
                VALUES (?, ?, ?, ?, ?, 'ENABLED', ?)
                """, pendingCode, name, channelLevel, trim(body.contactName()), trim(body.contactPhone()), actor.id());
        String code = generateCompanyCode(companyId);
        jdbcTemplate.update("UPDATE sys_company SET company_code = ? WHERE id = ?", code, companyId);
        if (body.upstreamCompanyId() != null) {
            jdbcTemplate.update("""
                    INSERT INTO sys_company_relation
                        (upstream_company_id, downstream_company_id, status, created_by)
                    VALUES (?, ?, 'ENABLED', ?)
                    """, body.upstreamCompanyId(), companyId, actor.id());
        }
        createRootOrganization(companyId, code, name, actor.id());
        long adminId = insertAndReturnId("""
                INSERT INTO sys_user
                    (username, password_hash, display_name, user_type, status, must_change_password, created_by, username_login_enabled, phone)
                VALUES (?, ?, ?, 'COMPANY_USER', 'ENABLED', 1, ?, 1, ?)
                """, code, passwordEncoder.encode(code), name + "管理员", actor.id(), adminPhone);
        jdbcTemplate.update("""
                INSERT INTO sys_user_company
                    (user_id, company_id, is_company_admin, status, created_by)
                VALUES (?, ?, 1, 'ENABLED', ?)
                """, adminId, companyId, actor.id());
        audit(actor, companyId, "COMPANY", "CREATE", companyId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("companyId", companyId);
        result.put("companyCode", code);
        result.put("companyName", name);
        result.put("channelLevel", channelLevel);
        result.put("administratorUsername", code);
        if (adminPhone != null) result.put("administratorPhone", adminPhone);
        result.put("initialPassword", code);
        return result;
    }

    @Transactional
    public void updateCompany(ManagementUser actor, long id, CompanyUpdate body) {
        requirePlatform(actor);
        int changed = jdbcTemplate.update("""
                UPDATE sys_company
                SET company_name = ?, contact_name = ?, contact_phone = ?, status = ?,
                    version = version + 1, updated_by = ?
                WHERE id = ? AND version = ? AND deleted_at IS NULL
                """, required(body.companyName(), "公司名称"), trim(body.contactName()), trim(body.contactPhone()),
                status(body.status()), actor.id(), id, body.version());
        requireUpdated(changed);
        jdbcTemplate.update("UPDATE sys_org_unit SET org_name = ?, updated_by = ? WHERE company_id = ? AND parent_id IS NULL AND deleted_at IS NULL",
                body.companyName().trim(), actor.id(), id);
        audit(actor, id, "COMPANY", "UPDATE", id);
    }

    public List<Map<String, Object>> listOrganizations(ManagementUser actor, Long requestedCompanyId) {
        long companyId = resolveCompany(actor, requestedCompanyId);
        var rows = jdbcTemplate.queryForList("""
                SELECT o.id, o.company_id AS companyId, o.parent_id AS parentId,
                       o.org_code AS orgCode, o.org_name AS orgName, o.org_path AS orgPath,
                       o.org_level AS orgLevel, o.manager_user_id AS managerUserId,
                       u.display_name AS managerName, o.manager_position_id AS managerPositionId,
                       mp.position_code AS managerPositionCode, mp.position_name AS managerPositionName,
                       o.contact_phone AS contactPhone,
                       o.description, o.status, o.version, o.created_at AS createdAt,
                       o.updated_at AS updatedAt,
                       CASE WHEN o.status = 'ENABLED' AND NOT EXISTS (
                           SELECT 1 FROM sys_org_unit a
                           WHERE a.company_id = o.company_id AND a.deleted_at IS NULL
                             AND a.status = 'DISABLED' AND o.org_path LIKE CONCAT(a.org_path, '%')
                       ) THEN 1 ELSE 0 END AS effectiveEnabled
                FROM sys_org_unit o
                LEFT JOIN sys_user u ON u.id = o.manager_user_id AND u.deleted_at IS NULL
                LEFT JOIN sys_position mp ON mp.id = o.manager_position_id
                    AND mp.company_id = o.company_id AND mp.deleted_at IS NULL
                WHERE o.company_id = ? AND o.deleted_at IS NULL
                ORDER BY o.org_level, o.org_name, o.created_at
                """, companyId);
        var jobs = jdbcTemplate.queryForList("""
                SELECT p.org_unit_id AS orgId,p.id,p.position_name AS name,p.position_code AS code
                FROM org_manager_jobs j JOIN sys_position p ON p.company_id=j.company_id AND p.id=j.position_id
                AND p.org_unit_id=j.org_unit_id WHERE j.company_id=? AND p.deleted_at IS NULL ORDER BY p.id
                """,companyId);
        var managers = jdbcTemplate.queryForList("""
                SELECT org_unit_id AS orgId,user_id AS id,display_name AS name,position_id AS positionId
                FROM org_active_manager WHERE company_id=? ORDER BY user_id
                """,companyId);
        for (var row : rows) {
            var selected = jobs.stream().filter(j -> j.get("orgId").equals(row.get("id"))).toList();
            row.put("managerPositions", selected);
            row.put("managerPositionIds", selected.stream().map(j -> j.get("id")).toList());
            var people = new LinkedHashMap<Object,Map<String,Object>>();
            managers.stream().filter(m -> m.get("orgId").equals(row.get("id")))
                    .forEach(m -> people.put(m.get("id"),m));
            row.put("managers",people.values());
        }
        return rows;
    }

    @Transactional
    public Map<String, Object> createOrganization(ManagementUser actor, Long requestedCompanyId, OrgSave body) {
        requireManager(actor, "system:org:create");
        long companyId = resolveCompany(actor, requestedCompanyId);
        String contactPhone = normalizeContactPhone(body.contactPhone());
        if (body.managerPositionId() != null || (body.managerPositionIds()!=null && !body.managerPositionIds().isEmpty())) {
            throw badRequest("新建组织暂不能设置负责人，请先创建岗位后编辑组织");
        }
        ParentOrg parent = parentOrganization(companyId, body.parentId());
        if (!"ENABLED".equals(parent.status())) {
            throw badRequest("上级组织已停用，不能创建下级组织");
        }
        String pendingCode = "PENDING-" + UUID.randomUUID().toString().substring(0, 8);
        long id = insertAndReturnId("""
                INSERT INTO sys_org_unit
                    (company_id, parent_id, org_code, org_name, org_path, org_level,
                     manager_user_id, manager_position_id, contact_phone, description, status, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, companyId, parent.id(), pendingCode, required(body.orgName(), "组织名称"),
                parent.path() + "pending/", parent.level() + 1, body.managerUserId(), body.managerPositionId(),
                contactPhone, trim(body.description()), status(body.status()), actor.id());
        String companyCode = companyCode(companyId);
        String code = "ORG-" + companyCode + "-" + String.format("%06d", id);
        String path = parent.path() + id + "/";
        jdbcTemplate.update("UPDATE sys_org_unit SET org_code = ?, org_path = ? WHERE id = ?", code, path, id);
        incrementCompanyAuthVersion(companyId);
        audit(actor, companyId, "ORG", "CREATE", id);
        return Map.of("id", id, "orgCode", code, "orgPath", path);
    }

    @Transactional
    public void updateOrganization(ManagementUser actor, long id, OrgSave body) {
        requireManager(actor, "system:org:update");
        String contactPhone = normalizeContactPhone(body.contactPhone());
        Map<String, Object> org = organization(id);
        long companyId = ((Number) org.get("companyId")).longValue();
        resolveCompany(actor, companyId);
        var current = jdbcTemplate.queryForList("SELECT position_id FROM org_manager_jobs WHERE company_id=? AND org_unit_id=? ORDER BY position_id",Long.class,companyId,id);
        if (body.managerPositionIds()==null && current.size()>1)
            throw badRequest("当前部门有多个负责人岗位，请刷新后使用多岗位设置");
        List<Long> selected = body.managerPositionIds()!=null ? body.managerPositionIds()
                : body.managerPositionId()==null ? List.of() : List.of(body.managerPositionId());
        if (selected.stream().anyMatch(java.util.Objects::isNull) || selected.stream().distinct().count()!=selected.size())
            throw badRequest("负责人岗位不能为空或重复");
        if (!selected.isEmpty() && body.managerUserId()!=null &&
                (!selected.stream().sorted().toList().equals(current) || !body.managerUserId().equals(
                  jdbcTemplate.queryForObject("SELECT manager_user_id FROM sys_org_unit WHERE id=?",Long.class,id))))
            throw badRequest("请确认解除个人负责人设置后再选择岗位");
        for (long position : selected.stream().sorted().toList()) validateManagerPosition(companyId,id,position);
        int expectedVersion = body.version() == null ? -1 : body.version();
        int changed = jdbcTemplate.update("""
                UPDATE sys_org_unit
                SET org_name = ?, manager_user_id = ?, manager_position_id = ?, contact_phone = ?, description = ?, status = ?,
                    version = version + 1, updated_by = ?
                WHERE id = ? AND company_id = ? AND version = ? AND deleted_at IS NULL
                """, required(body.orgName(), "组织名称"), body.managerUserId(), selected.size()==1 ? selected.getFirst() : null,
                contactPhone, trim(body.description()), status(body.status()), actor.id(), id, companyId, expectedVersion);
        requireUpdated(changed);
        jdbcTemplate.update("DELETE FROM sys_org_manager_position WHERE company_id=? AND org_unit_id=?",companyId,id);
        for (long position : selected)
            jdbcTemplate.update("INSERT INTO sys_org_manager_position(company_id,org_unit_id,position_id,created_by) VALUES(?,?,?,?)",
                    companyId,id,position,actor.id());
        Long currentParent = asNullableLong(org.get("parentId"));
        if (currentParent == null && body.parentId() != null) {
            throw badRequest("公司根组织不能移动");
        }
        if (currentParent != null && body.parentId() != null && !currentParent.equals(body.parentId())) {
            moveOrganization(companyId, id, body.parentId());
        }
        incrementCompanyAuthVersion(companyId);
        audit(actor, companyId, "ORG", "UPDATE", id);
    }

    public Map<String, Object> organizationDeleteImpact(ManagementUser actor, long id) {
        Map<String, Object> org = organization(id);
        long companyId = ((Number) org.get("companyId")).longValue();
        resolveCompany(actor, companyId);
        String path = (String) org.get("orgPath");
        int children = count("SELECT COUNT(*) FROM sys_org_unit WHERE company_id = ? AND org_path LIKE ? AND id <> ? AND deleted_at IS NULL",
                companyId, path + "%", id);
        int positions = count("SELECT COUNT(*) FROM sys_position WHERE company_id = ? AND org_unit_id = ? AND deleted_at IS NULL",
                companyId, id);
        int users = count("""
                SELECT COUNT(DISTINCT up.user_id) FROM sys_user_position up
                JOIN sys_position p ON p.id = up.position_id AND p.deleted_at IS NULL
                WHERE up.company_id = ? AND p.org_unit_id = ? AND up.status = 'ENABLED' AND up.deleted_at IS NULL
                """, companyId, id);
        boolean root = org.get("parentId") == null;
        return Map.of("childOrganizations", children, "positions", positions, "users", users,
                "rootOrganization", root, "canDelete", !root && children == 0 && positions == 0 && users == 0);
    }

    @Transactional
    public void deleteOrganization(ManagementUser actor, long id) {
        requireManager(actor, "system:org:delete");
        Map<String, Object> impact = organizationDeleteImpact(actor, id);
        if (!Boolean.TRUE.equals(impact.get("canDelete"))) {
            throw badRequest("该组织仍有下级组织、岗位或用户，不能删除");
        }
        Map<String, Object> org = organization(id);
        long companyId = ((Number) org.get("companyId")).longValue();
        jdbcTemplate.update("UPDATE sys_org_unit SET deleted_at = NOW(), updated_by = ? WHERE id = ?", actor.id(), id);
        incrementCompanyAuthVersion(companyId);
        audit(actor, companyId, "ORG", "DELETE", id);
    }

    public List<Map<String, Object>> listPositions(ManagementUser actor, Long requestedCompanyId, Long orgUnitId) {
        long companyId = resolveCompany(actor, requestedCompanyId);
        var positions = jdbcTemplate.queryForList("""
                SELECT p.id, p.company_id AS companyId, p.org_unit_id AS orgUnitId,
                       o.org_name AS orgName, p.position_code AS positionCode,
                       p.position_name AS positionName, p.responsibilities, p.status, p.version,
                       COUNT(DISTINCT up.user_id) AS userCount,
                       COUNT(DISTINCT pp.permission_id) AS permissionCount,
                       p.created_at AS createdAt, p.updated_at AS updatedAt
                FROM sys_position p
                JOIN sys_org_unit o ON o.id = p.org_unit_id AND o.company_id = p.company_id
                LEFT JOIN sys_user_position up ON up.position_id = p.id
                    AND up.status = 'ENABLED' AND up.deleted_at IS NULL
                LEFT JOIN sys_position_permission pp ON pp.position_id = p.id
                WHERE p.company_id = ? AND p.deleted_at IS NULL
                  AND (? IS NULL OR p.org_unit_id = ?)
                GROUP BY p.id, p.company_id, p.org_unit_id, o.org_name, p.position_code,
                         p.position_name, p.responsibilities, p.status, p.version,
                         p.created_at, p.updated_at
                ORDER BY o.org_name, p.position_name, p.created_at
                """, companyId, orgUnitId, orgUnitId);
        if (orgUnitId != null) {
            var members = jdbcTemplate.queryForList("""
                    SELECT up.position_id AS positionId,u.id,u.display_name AS name FROM sys_user_position up
                    JOIN sys_position p ON p.id=up.position_id AND p.company_id=up.company_id
                    JOIN sys_user u ON u.id=up.user_id AND u.status='ENABLED' AND u.deleted_at IS NULL
                    JOIN sys_user_company uc ON uc.user_id=u.id AND uc.company_id=up.company_id
                    WHERE up.company_id=? AND p.org_unit_id=? AND up.status='ENABLED' AND up.deleted_at IS NULL
                    AND uc.status='ENABLED' AND uc.deleted_at IS NULL ORDER BY u.id
                    """,companyId,orgUnitId);
            for (var position : positions) position.put("members", members.stream()
                    .filter(m -> m.get("positionId").equals(position.get("id"))).toList());
        }
        return positions;
    }

    @Transactional
    public Map<String, Object> createPosition(ManagementUser actor, Long requestedCompanyId, PositionSave body) {
        requireManager(actor, "system:position:create");
        long companyId = resolveCompany(actor, requestedCompanyId);
        organizationInCompany(companyId, body.orgUnitId());
        String pendingCode = "PENDING-" + UUID.randomUUID().toString().substring(0, 8);
        long id = insertAndReturnId("""
                INSERT INTO sys_position
                    (company_id, org_unit_id, position_code, position_name, responsibilities, status, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, companyId, body.orgUnitId(), pendingCode, required(body.positionName(), "岗位名称"),
                trim(body.responsibilities()), status(body.status()), actor.id());
        String code = "POS-" + companyCode(companyId) + "-" + String.format("%06d", id);
        jdbcTemplate.update("UPDATE sys_position SET position_code = ? WHERE id = ?", code, id);
        incrementCompanyAuthVersion(companyId);
        audit(actor, companyId, "POSITION", "CREATE", id);
        return Map.of("id", id, "positionCode", code);
    }

    @Transactional
    public void updatePosition(ManagementUser actor, long id, PositionSave body) {
        requireManager(actor, "system:position:update");
        long companyId = positionCompany(id);
        resolveCompany(actor, companyId);
        organizationInCompany(companyId, body.orgUnitId());
        Long previousOrg = jdbcTemplate.queryForObject("SELECT org_unit_id FROM sys_position WHERE id=? AND company_id=? FOR UPDATE",
                Long.class,id,companyId);
        if ((!body.orgUnitId().equals(previousOrg) || !"ENABLED".equals(status(body.status()))) && managerPosition(companyId,id))
            throw badRequest("该岗位是部门负责人岗位，请先解除关联再停用或调整部门");
        int changed = jdbcTemplate.update("""
                UPDATE sys_position
                SET org_unit_id = ?, position_name = ?, responsibilities = ?, status = ?,
                    version = version + 1, updated_by = ?
                WHERE id = ? AND company_id = ? AND version = ? AND deleted_at IS NULL
                """, body.orgUnitId(), required(body.positionName(), "岗位名称"), trim(body.responsibilities()),
                status(body.status()), actor.id(), id, companyId,
                body.version() == null ? -1 : body.version());
        requireUpdated(changed);
        incrementCompanyAuthVersion(companyId);
        audit(actor, companyId, "POSITION", "UPDATE", id);
    }

    private boolean managerPosition(long companyId,long position) {
        return count("""
            SELECT COUNT(*) FROM org_manager_jobs j JOIN sys_org_unit o ON o.company_id=j.company_id AND o.id=j.org_unit_id
            WHERE j.company_id=? AND j.position_id=? AND o.deleted_at IS NULL
            """, companyId, position)>0;
    }

    public Map<String, Object> positionDeleteImpact(ManagementUser actor, long id) {
        long companyId = positionCompany(id);
        resolveCompany(actor, companyId);
        int users = count("SELECT COUNT(*) FROM sys_user_position WHERE company_id = ? AND position_id = ? AND status = 'ENABLED' AND deleted_at IS NULL",
                companyId, id);
        boolean manager = managerPosition(companyId,id);
        return Map.of("users", users, "managerPosition",manager,"canDelete", users == 0 && !manager);
    }

    @Transactional
    public void deletePosition(ManagementUser actor, long id) {
        requireManager(actor, "system:position:delete");
        jdbcTemplate.queryForObject("SELECT id FROM sys_position WHERE id=? FOR UPDATE",Long.class,id);
        Map<String, Object> impact = positionDeleteImpact(actor, id);
        if (Boolean.TRUE.equals(impact.get("managerPosition"))) throw badRequest("请先解除部门负责人岗位关联");
        if (!Boolean.TRUE.equals(impact.get("canDelete"))) {
            throw badRequest("该岗位仍有用户，不能删除");
        }
        long companyId = positionCompany(id);
        jdbcTemplate.update("UPDATE sys_position SET deleted_at = NOW(), updated_by = ? WHERE id = ?", actor.id(), id);
        jdbcTemplate.update("DELETE FROM sys_position_permission WHERE position_id = ?", id);
        incrementCompanyAuthVersion(companyId);
        audit(actor, companyId, "POSITION", "DELETE", id);
    }

    /**
     * Bind an assistant review to the live employee, their membership, and the proposed job.
     * A position change increments auth_version but does not increment sys_user.version.
     * Lock the same rows again inside the conversation write transaction.
     */
    public String staffReview(ManagementUser actor, Long employee, Long position, Long department,
                              boolean lock) {
        long company = resolveCompany(actor, actor.companyId());
        String suffix = lock ? " FOR UPDATE" : "";
        StringBuilder state = new StringBuilder();
        if (employee != null) {
            if (employee == actor.id()) throw badRequest("请由其他管理员办理本人的账号或岗位变更");
            var members = jdbcTemplate.queryForList("""
                    SELECT u.version,u.auth_version,u.status,uc.id,uc.is_company_admin,up.position_id
                    FROM sys_user u JOIN sys_user_company uc ON uc.user_id=u.id AND uc.company_id=?
                    LEFT JOIN sys_user_position up ON up.company_id=uc.company_id AND up.user_id=u.id
                        AND up.status='ENABLED' AND up.deleted_at IS NULL
                    WHERE u.id=? AND u.user_type='COMPANY_USER' AND u.deleted_at IS NULL
                        AND uc.status='ENABLED' AND uc.deleted_at IS NULL
                    """ + suffix, company, employee);
            if (members.size()!=1 || userCompany(employee)!=company) throw badRequest("员工已不在当前公司，请重新选择");
            var member = members.getFirst();
            if (Boolean.TRUE.equals(member.get("is_company_admin")) || "1".equals(String.valueOf(member.get("is_company_admin"))))
                throw badRequest("不支持通过助手变更公司管理员账号");
            state.append(employee).append(member);
        }
        if (position!=null) {
            var jobs = jdbcTemplate.queryForList("""
                    SELECT p.version,p.org_unit_id,o.version AS orgVersion,o.org_path,o.manager_position_id
                    FROM sys_position p JOIN sys_org_unit o ON p.org_unit_id=o.id AND o.company_id=p.company_id
                    WHERE p.id=? AND p.company_id=? AND p.status='ENABLED' AND p.deleted_at IS NULL
                      AND o.status='ENABLED' AND o.deleted_at IS NULL
                    """ + suffix,position,company);
            if(jobs.size()!=1) throw badRequest("岗位或所属部门已不可用，请重新选择");
            var job=jobs.getFirst();
            var parents = jdbcTemplate.queryForList("""
                    SELECT id,status,version FROM sys_org_unit
                    WHERE company_id=? AND ? LIKE CONCAT(org_path,'%') AND deleted_at IS NULL ORDER BY id
                    """ + suffix, company,job.get("org_path"));
            if(parents.stream().anyMatch(o->!"ENABLED".equals(o.get("status"))))
                throw badRequest("上级部门已停用，请重新选择岗位");
            var permissions=jdbcTemplate.queryForList("""
                    SELECT pp.permission_id,p.permission_code,p.status FROM sys_position_permission pp
                    JOIN sys_permission p ON p.id=pp.permission_id AND p.deleted_at IS NULL
                    WHERE pp.company_id=? AND pp.position_id=? ORDER BY pp.permission_id
                    """ + suffix,company,position);
            if(!actor.roles().contains("COMPANY_ADMIN") && !actor.permissions().contains("*") &&
                (managerPosition(company,position) ||
                 permissions.stream().anyMatch(r->!actor.permissions().contains(r.get("permission_code")))))
                throw new ManagementException(HttpStatus.FORBIDDEN,"不能授予超出本人权限范围的岗位");
            state.append(position).append(job).append(parents).append(permissions);
        }
        if (department!=null) {
            var rows = jdbcTemplate.queryForList("""
                    SELECT id,version,manager_user_id,manager_position_id FROM sys_org_unit
                    WHERE company_id=? AND id=? AND status='ENABLED' AND deleted_at IS NULL
                    """ + suffix,company,department);
            if(rows.size()!=1) throw badRequest("部门已不可用，请重新查询");
            state.append(rows);
        }
        return UUID.nameUUIDFromBytes(state.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    public List<Map<String, Object>> listUsers(ManagementUser actor, Long requestedCompanyId, String keyword) {
        long companyId = resolveCompany(actor, requestedCompanyId);
        String search = keyword == null || keyword.isBlank() ? "%" : "%" + keyword.trim() + "%";
        return jdbcTemplate.queryForList("""
                SELECT u.id, u.user_type AS userType, u.display_name AS displayName, u.phone, u.email,
                       EXISTS(SELECT 1 FROM sys_user peer WHERE peer.phone=u.phone
                           AND peer.id<>u.id AND peer.deleted_at IS NULL) AS phoneLocked,
                       u.status, u.must_change_password AS mustChangePassword,
                       u.last_login_at AS lastLoginAt, u.version,
                       uc.company_id AS companyId, c.company_name AS companyName,
                       uc.is_company_admin AS companyAdmin,
                       MAX(p.id) AS positionId, MAX(p.org_unit_id) AS orgUnitId,
                       MAX(p.position_name) AS positionName, GROUP_CONCAT(DISTINCT org.org_name ORDER BY org.org_name SEPARATOR '、') AS departmentName
                FROM sys_user u
                JOIN sys_user_company uc ON uc.user_id = u.id
                    AND uc.status = 'ENABLED' AND uc.deleted_at IS NULL
                JOIN sys_company c ON c.id = uc.company_id AND c.deleted_at IS NULL
                LEFT JOIN sys_user_position up ON up.user_id = u.id AND up.company_id = uc.company_id
                    AND up.status = 'ENABLED' AND up.deleted_at IS NULL
                LEFT JOIN sys_position p ON p.id = up.position_id AND p.deleted_at IS NULL
                LEFT JOIN sys_org_unit org ON org.company_id=uc.company_id AND org.id=p.org_unit_id AND org.deleted_at IS NULL
                WHERE uc.company_id = ? AND u.deleted_at IS NULL
                  AND (u.display_name LIKE ? OR COALESCE(u.phone, '') LIKE ?)
                GROUP BY u.id, u.display_name, u.phone, u.email, u.status,
                         u.must_change_password, u.last_login_at, u.version,
                         uc.company_id, c.company_name, uc.is_company_admin
                ORDER BY uc.is_company_admin DESC, u.created_at
                """, companyId, search, search);
    }

    @Transactional
    public Map<String, Object> createUser(ManagementUser actor, UserCreate body) {
        requireManager(actor, "system:user:create");
        long companyId = resolveCompany(actor, body.companyId());
        String phone = UserPhone.validate(jdbcTemplate, required(body.phone(), "手机号"), null);
        long userId = insertAndReturnId("""
                INSERT INTO sys_user
                    (password_hash, display_name, user_type, phone, email,
                     status, must_change_password, created_by)
                VALUES (?, ?, 'COMPANY_USER', ?, ?, 'ENABLED', 1, ?)
                """, passwordEncoder.encode(DEFAULT_USER_PASSWORD), required(body.displayName(), "用户姓名"),
                phone, trim(body.email()), actor.id());
        jdbcTemplate.update("""
                INSERT INTO sys_user_company
                    (user_id, company_id, is_company_admin, status, created_by)
                VALUES (?, ?, ?, 'ENABLED', ?)
                """, userId, companyId, body.companyAdmin() ? 1 : 0, actor.id());
        replaceUserPosition(actor, companyId, userId, new UserPosition(body.positionId()));
        audit(actor, companyId, "USER", "CREATE", userId);
        return Map.of("id", userId);
    }

    public List<Map<String, Object>> crossCompanyAccounts(ManagementUser actor, String phone) {
        requirePlatform(actor);
        return jdbcTemplate.queryForList("""
                SELECT u.id AS userId, u.display_name AS displayName, u.phone, u.email,
                       c.id AS companyId, c.company_name AS companyName, c.status AS companyStatus,
                       CASE WHEN uc.status='ENABLED' THEN u.status ELSE 'DISABLED' END AS status,
                       p.position_name AS positionName, o.org_name AS departmentName,
                       ep.id AS profileId
                FROM sys_user u
                JOIN sys_user_company uc ON uc.user_id=u.id AND uc.deleted_at IS NULL
                JOIN sys_company c ON c.id=uc.company_id AND c.deleted_at IS NULL
                LEFT JOIN sys_user_position up ON up.user_id=u.id AND up.company_id=c.id
                    AND up.status='ENABLED' AND up.deleted_at IS NULL
                LEFT JOIN sys_position p ON p.id=up.position_id AND p.company_id=c.id AND p.deleted_at IS NULL
                LEFT JOIN sys_org_unit o ON o.id=p.org_unit_id AND o.company_id=c.id AND o.deleted_at IS NULL
                LEFT JOIN hr_employee_profile ep ON ep.user_id=u.id AND ep.company_id=c.id AND ep.deleted_at IS NULL
                WHERE u.phone=? AND u.user_type='COMPANY_USER' AND u.deleted_at IS NULL
                ORDER BY c.company_name, u.id
                """, UserPhone.normalize(phone));
    }

    @Transactional
    public Map<String, Object> createCrossCompanyAccount(ManagementUser actor, CrossCompanyCreate body) {
        requirePlatform(actor);
        UserPhone.lock(jdbcTemplate);
        String phone = UserPhone.normalize(body.phone());
        var company = jdbcTemplate.queryForList("""
                SELECT id FROM sys_company WHERE id=? AND status='ENABLED' AND deleted_at IS NULL FOR UPDATE
                """, body.companyId());
        if (company.isEmpty()) throw badRequest("请选择已启用的目标公司");
        var source = jdbcTemplate.queryForList("""
                SELECT u.id FROM sys_user u JOIN sys_user_company uc ON uc.user_id=u.id
                WHERE u.id=? AND u.phone=? AND u.user_type='COMPANY_USER' AND u.deleted_at IS NULL
                  AND uc.company_id=? AND uc.deleted_at IS NULL FOR UPDATE
                """, body.sourceUserId(), phone, body.sourceCompanyId());
        if (source.isEmpty()) throw badRequest("来源账号已变更，请重新查询");
        var duplicates = jdbcTemplate.queryForList("""
                SELECT u.id FROM sys_user u JOIN sys_user_company uc ON uc.user_id=u.id
                WHERE u.phone=? AND u.deleted_at IS NULL AND uc.company_id=? AND uc.deleted_at IS NULL FOR UPDATE
                """, phone, body.companyId());
        if (!duplicates.isEmpty()) throw new ManagementException(HttpStatus.CONFLICT, "该人员在目标公司已有账号");
        var profiles = jdbcTemplate.queryForList("""
                SELECT id FROM hr_employee_profile WHERE user_id=? AND company_id=? AND deleted_at IS NULL FOR UPDATE
                """, Long.class, body.sourceUserId(), body.sourceCompanyId());
        Long sourceProfileId = profiles.isEmpty() ? null : profiles.getFirst();
        if (!java.util.Objects.equals(sourceProfileId, body.sourceProfileId())) {
            throw new ManagementException(HttpStatus.CONFLICT, "来源档案已变更，请重新查询");
        }

        jdbcTemplate.update("UPDATE sys_user SET account_link_id=COALESCE(account_link_id, id) WHERE id=?",
                body.sourceUserId());
        long userId = insertAndReturnId("""
                INSERT INTO sys_user(password_hash, display_name, user_type, phone, email,
                    status, must_change_password, created_by, account_link_id)
                SELECT password_hash, display_name, 'COMPANY_USER', phone, email,
                    'ENABLED', must_change_password, ?, account_link_id
                FROM sys_user WHERE id=?
                """, actor.id(), body.sourceUserId());
        jdbcTemplate.update("""
                INSERT INTO sys_user_company(user_id, company_id, is_company_admin, status, created_by)
                VALUES (?, ?, ?, 'ENABLED', ?)
                """, userId, body.companyId(), body.companyAdmin() ? 1 : 0, actor.id());
        replaceUserPosition(actor, body.companyId(), userId, new UserPosition(body.positionId()));

        if (sourceProfileId != null) {
            long profileId = insertAndReturnId("""
                    INSERT INTO hr_employee_profile(source_profile_id,user_id,company_id,candidate_name,gender,
                        birth_date,id_type,id_number_ciphertext,id_number_hash,phone,email,address_ciphertext,
                        emergency_contact_name,emergency_contact_relation,emergency_contact_phone,status)
                    SELECT id,?,?,candidate_name,gender,birth_date,id_type,id_number_ciphertext,id_number_hash,
                        phone,email,address_ciphertext,emergency_contact_name,emergency_contact_relation,
                        emergency_contact_phone,'LOCKED'
                    FROM hr_employee_profile WHERE id=?
                    """, userId, body.companyId(), sourceProfileId);
            jdbcTemplate.update("""
                    INSERT INTO hr_employee_education(profile_id,start_month,end_month,education_level,school_name,sort_order)
                    SELECT ?,start_month,end_month,education_level,school_name,sort_order
                    FROM hr_employee_education WHERE profile_id=?
                    """, profileId, sourceProfileId);
        }
        audit(actor, body.companyId(), "USER", "ADD_COMPANY_ACCOUNT", userId);
        return Map.of("id", userId, "profileCopied", sourceProfileId != null);
    }

    @Transactional
    public void changeCrossCompanyPhone(ManagementUser actor, String phone, long sourceUserId, String newPhone) {
        requirePlatform(actor);
        UserPhone.lock(jdbcTemplate);
        String oldPhone = UserPhone.normalize(phone);
        String nextPhone = UserPhone.validate(jdbcTemplate, UserPhone.normalize(newPhone), null);
        var accounts = jdbcTemplate.queryForList("""
                SELECT id FROM sys_user
                WHERE phone=? AND user_type='COMPANY_USER' AND deleted_at IS NULL FOR UPDATE
                """, Long.class, oldPhone);
        if (!accounts.contains(sourceUserId)) throw badRequest("来源账号已变更，请重新查询");
        for (long id : accounts) {
            jdbcTemplate.update("""
                    UPDATE sys_user SET phone=?, auth_version=auth_version+1, version=version+1, updated_by=? WHERE id=?
                    """, nextPhone, actor.id(), id);
            jdbcTemplate.update("UPDATE hr_employee_profile SET phone=? WHERE user_id=? AND deleted_at IS NULL",
                    nextPhone, id);
            var memberships = jdbcTemplate.queryForList(
                    "SELECT company_id FROM sys_user_company WHERE user_id=? AND deleted_at IS NULL", Long.class, id);
            for (long companyId : memberships) audit(actor, companyId, "USER", "CHANGE_LOGIN_PHONE", id);
        }
    }

    @Transactional
    public void updateUser(ManagementUser actor, long id, UserUpdate body) {
        requireManager(actor, "system:user:update");
        long companyId = userCompany(id);
        resolveCompany(actor, companyId);
        boolean targetWasAdmin = isCompanyAdmin(id, companyId);
        boolean targetWillAdmin = body.companyAdmin() == null ? targetWasAdmin : body.companyAdmin();
        String targetStatus = status(body.status());
        if (targetWasAdmin && (!targetWillAdmin || "DISABLED".equals(targetStatus))) {
            requireAnotherCompanyAdmin(companyId, id);
        }
        if (!targetWillAdmin && userPositionId(companyId, id) == null) {
            throw badRequest("普通用户必须先分配岗位");
        }
        String phone = UserPhone.validate(jdbcTemplate, body.phone(), id);
        int changed = jdbcTemplate.update("""
                UPDATE sys_user
                SET display_name = ?, phone = ?, email = ?, status = ?,
                    auth_version = auth_version + 1, version = version + 1, updated_by = ?
                WHERE id = ? AND version = ? AND user_type = 'COMPANY_USER' AND deleted_at IS NULL
                """, required(body.displayName(), "用户姓名"), phone, trim(body.email()),
                targetStatus, actor.id(), id, body.version() == null ? -1 : body.version());
        requireUpdated(changed);
        jdbcTemplate.update("""
                UPDATE hr_employee_profile SET candidate_name=?,phone=?,email=?,updated_at=NOW()
                WHERE user_id=? AND deleted_at IS NULL
                """, required(body.displayName(), "用户姓名"), phone, trim(body.email()), id);
        jdbcTemplate.update("UPDATE sys_user_company SET is_company_admin = ?, updated_by = ? WHERE user_id = ? AND company_id = ? AND deleted_at IS NULL",
                targetWillAdmin ? 1 : 0, actor.id(), id, companyId);
        incrementCompanyAuthVersion(companyId);
        audit(actor, companyId, "USER", "UPDATE", id);
    }

    @Transactional
    public void deleteEmployeeProfile(ManagementUser actor, long profileId) {
        if (actor.companyId() == null || !actor.roles().contains("COMPANY_ADMIN")) {
            throw new ManagementException(HttpStatus.FORBIDDEN, "仅公司管理员可以删除人员档案");
        }
        long companyId = actor.companyId();
        var profiles = jdbcTemplate.queryForList("""
                SELECT user_id FROM hr_employee_profile
                WHERE company_id = ? AND id = ? AND deleted_at IS NULL FOR UPDATE
                """, companyId, profileId);
        if (profiles.isEmpty()) throw notFound("人员档案不存在");

        var linkedAccounts = jdbcTemplate.queryForList("""
                SELECT u.id FROM sys_user u
                JOIN sys_user_company uc ON uc.user_id = u.id AND uc.company_id = ?
                WHERE u.id = ? AND u.deleted_at IS NULL AND uc.deleted_at IS NULL
                FOR UPDATE
                """, Long.class, companyId, profiles.get(0).get("user_id"));
        if (!linkedAccounts.isEmpty()) {
            deleteUser(actor, linkedAccounts.get(0), companyId);
        }

        jdbcTemplate.update("""
                UPDATE hr_employee_profile SET deleted_at = NOW()
                WHERE company_id = ? AND id = ?
                """, companyId, profileId);
        jdbcTemplate.update("""
                UPDATE hr_employee_profile_change_request
                SET status = 'CANCELLED', review_comment = '人员档案已删除',
                    reviewed_by = ?, reviewed_at = NOW(), updated_at = NOW()
                WHERE company_id = ? AND profile_id = ? AND status = 'PENDING'
                """, actor.id(), companyId, profileId);
        audit(actor, companyId, "HR_PROFILE", "DELETE", profileId);
    }

    /**
     * 按公司解除用户关系并软删除账号（仅当其已无其他有效公司关系时）。
     * 历史业务记录保留原用户 ID，避免删除人员时破坏审计与业务归属信息。
     */
    @Transactional
    public void deleteUser(ManagementUser actor, long userId, Long requestedCompanyId) {
        deleteUser(actor, userId, requestedCompanyId, null);
    }

    @Transactional
    public void deleteUser(ManagementUser actor, long userId, Long requestedCompanyId, Integer expectedVersion) {
        requireManager(actor, "system:user:delete");
        long companyId = resolveCompany(actor, requestedCompanyId);
        if (actor.id() == userId) {
            throw badRequest("不能删除当前登录用户");
        }
        List<Map<String, Object>> targets = jdbcTemplate.queryForList("""
                SELECT u.version, u.user_type AS userType, uc.is_company_admin AS companyAdmin
                FROM sys_user u JOIN sys_user_company uc ON uc.user_id = u.id
                WHERE u.id = ? AND uc.company_id = ? AND u.deleted_at IS NULL
                  AND uc.deleted_at IS NULL
                FOR UPDATE
                """, userId, companyId);
        if (targets.isEmpty()) {
            throw notFound("当前公司中不存在该有效用户");
        }
        Map<String, Object> target = targets.get(0);
        if (expectedVersion != null && expectedVersion.intValue() != ((Number) target.get("version")).intValue()) {
            throw new ManagementException(HttpStatus.CONFLICT, "用户资料已变化，请重新核对");
        }
        if (!"COMPANY_USER".equals(target.get("userType"))) {
            throw badRequest("不能删除平台管理员账号");
        }
        if (Boolean.TRUE.equals(target.get("companyAdmin"))
                || (target.get("companyAdmin") instanceof Number flag && flag.intValue() == 1)) {
            requireAnotherCompanyAdmin(companyId, userId);
        }

        jdbcTemplate.update("""
                UPDATE sys_user_company
                SET status = 'DISABLED', left_at = COALESCE(left_at, NOW()), deleted_at = NOW(), updated_by = ?
                WHERE user_id = ? AND company_id = ? AND deleted_at IS NULL
                """, actor.id(), userId, companyId);
        jdbcTemplate.update("""
                UPDATE sys_user_position
                SET status = 'DISABLED', updated_by = ?
                WHERE user_id = ? AND company_id = ? AND status = 'ENABLED' AND deleted_at IS NULL
                """, actor.id(), userId, companyId);
        jdbcTemplate.update("DELETE FROM sys_user_permission WHERE company_id = ? AND user_id = ?", companyId, userId);
        jdbcTemplate.update("""
                UPDATE sys_org_unit SET manager_user_id = NULL, updated_by = ?
                WHERE company_id = ? AND manager_user_id = ? AND deleted_at IS NULL
                """, actor.id(), companyId, userId);

        int remainingCompanies = count("""
                SELECT COUNT(*) FROM sys_user_company
                WHERE user_id = ? AND status = 'ENABLED' AND deleted_at IS NULL
                """, userId);
        if (remainingCompanies == 0) {
            jdbcTemplate.update("""
                    UPDATE sys_user SET status = 'DISABLED', deleted_at = NOW(),
                        auth_version = auth_version + 1, version = version + 1, updated_by = ?
                    WHERE id = ? AND deleted_at IS NULL
                    """, actor.id(), userId);
        } else {
            // 用户仍在其他公司任职，保留账号但递增版本使现有登录会话重新校验成员关系。
            jdbcTemplate.update("UPDATE sys_user SET auth_version = auth_version + 1, updated_by = ? WHERE id = ? AND deleted_at IS NULL",
                    actor.id(), userId);
        }
        incrementCompanyAuthVersion(companyId);
        audit(actor, companyId, "USER", "DELETE", userId);
    }

    @Transactional
    public void replaceUserPosition(ManagementUser actor, long companyId, long userId, UserPosition body) {
        requireManager(actor, "system:user:assign-position");
        resolveCompany(actor, companyId);
        if (userCompany(userId) != companyId) {
            throw badRequest("用户不属于当前公司");
        }
        Long positionId = body == null ? null : body.positionId();
        if (positionId == null && !isCompanyAdmin(userId, companyId)) {
            throw badRequest("普通用户必须选择岗位");
        }
        if (positionId != null && (positionCompany(positionId) != companyId || count("""
                SELECT COUNT(*) FROM sys_position
                WHERE id=? AND company_id=? AND status='ENABLED' AND deleted_at IS NULL
                """, positionId, companyId) == 0)) {
            throw badRequest("岗位不存在、已停用或不属于当前公司");
        }
        jdbcTemplate.update("DELETE FROM sys_user_position WHERE company_id = ? AND user_id = ?", companyId, userId);
        if (positionId != null) {
            jdbcTemplate.update("""
                    INSERT INTO sys_user_position
                        (company_id, user_id, position_id, status, created_by)
                    VALUES (?, ?, ?, 'ENABLED', ?)
                    """, companyId, userId, positionId, actor.id());
        }
        jdbcTemplate.update("UPDATE sys_user SET auth_version = auth_version + 1 WHERE id = ?", userId);
        incrementCompanyAuthVersion(companyId);
        audit(actor, companyId, "USER", "ASSIGN_POSITION", userId);
    }

    @Transactional
    public void resetPassword(ManagementUser actor, long userId, ResetPassword body) {
        requireManager(actor, "system:user:reset-password");
        long companyId = userCompany(userId);
        resolveCompany(actor, companyId);
        validatePassword(body.newPassword());
        UserPhone.lock(jdbcTemplate);
        String phone = jdbcTemplate.queryForObject("SELECT phone FROM sys_user WHERE id=? AND deleted_at IS NULL FOR UPDATE",
                String.class, userId);
        if (phone != null && UserPhone.hasOtherAccount(jdbcTemplate, phone, userId) && !isPlatform(actor)) {
            throw new ManagementException(HttpStatus.FORBIDDEN, "跨公司账号的密码请由本人或平台管理员重置");
        }
        jdbcTemplate.update("""
                UPDATE sys_user target JOIN sys_user source ON source.id=?
                    AND (target.id=source.id OR (target.account_link_id=source.account_link_id AND target.phone=source.phone))
                SET target.password_hash = ?, target.must_change_password = 1, target.password_changed_at = NOW(),
                    target.auth_version = target.auth_version + 1, target.version = target.version + 1, target.updated_by = ?
                WHERE target.user_type = 'COMPANY_USER' AND target.deleted_at IS NULL AND source.deleted_at IS NULL
                """, userId, passwordEncoder.encode(body.newPassword()), actor.id());
        audit(actor, companyId, "USER", "RESET_PASSWORD", userId);
    }

    public List<Map<String, Object>> listPermissions(ManagementUser actor) {
        requireManager(actor, "system:position:permission");
        return jdbcTemplate.queryForList("""
                SELECT id, parent_id AS parentId, permission_code AS permissionCode,
                       permission_name AS permissionName, permission_kind AS permissionKind,
                       module_code AS moduleCode, status
                FROM sys_permission WHERE deleted_at IS NULL AND status = 'ENABLED'
                ORDER BY module_code, id
                """);
    }

    public List<Long> positionPermissions(ManagementUser actor, long positionId) {
        long companyId = positionCompany(positionId);
        resolveCompany(actor, companyId);
        return jdbcTemplate.queryForList(
                "SELECT permission_id FROM sys_position_permission WHERE company_id = ? AND position_id = ? ORDER BY permission_id",
                Long.class, companyId, positionId);
    }

    @Transactional
    public void replacePositionPermissions(ManagementUser actor, long positionId, PositionPermissions body) {
        requireManager(actor, "system:position:permission");
        long companyId = positionCompany(positionId);
        resolveCompany(actor, companyId);
        List<Long> permissionIds = body.permissionIds() == null ? List.of() : body.permissionIds().stream().distinct().toList();
        for (Long permissionId : permissionIds) {
            if (count("SELECT COUNT(*) FROM sys_permission WHERE id = ? AND status = 'ENABLED' AND deleted_at IS NULL", permissionId) == 0) {
                throw badRequest("权限节点不存在或已停用");
            }
        }
        jdbcTemplate.update("DELETE FROM sys_position_permission WHERE company_id = ? AND position_id = ?", companyId, positionId);
        for (Long permissionId : permissionIds) {
            jdbcTemplate.update("""
                    INSERT INTO sys_position_permission (company_id, position_id, permission_id, created_by)
                    VALUES (?, ?, ?, ?)
                    """, companyId, positionId, permissionId, actor.id());
        }
        incrementCompanyAuthVersion(companyId);
        audit(actor, companyId, "POSITION", "SET_PERMISSION", positionId);
    }

    public Map<String, Object> userPosition(ManagementUser actor, long userId) {
        long companyId = userCompany(userId);
        resolveCompany(actor, companyId);
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT up.position_id AS positionId, p.position_code AS positionCode,
                       p.position_name AS positionName, p.org_unit_id AS orgUnitId,
                       o.org_name AS orgName
                FROM sys_user_position up
                JOIN sys_position p ON p.id = up.position_id AND p.deleted_at IS NULL
                JOIN sys_org_unit o ON o.id = p.org_unit_id AND o.deleted_at IS NULL
                WHERE up.company_id = ? AND up.user_id = ?
                  AND up.status = 'ENABLED' AND up.deleted_at IS NULL
                """, companyId, userId);
        return rows.isEmpty() ? Map.of() : rows.get(0);
    }

    public Map<String, Object> userPermissions(ManagementUser actor, long userId) {
        requirePermissionAdministrator(actor);
        long companyId = userCompany(userId);
        resolveCompany(actor, companyId);
        if (isCompanyAdmin(userId, companyId)) {
            throw badRequest("公司管理员拥有全部权限，无需配置用户权限");
        }
        List<Long> positionIds = jdbcTemplate.queryForList("""
                SELECT pp.permission_id
                FROM sys_user_position up
                JOIN sys_position_permission pp ON pp.company_id=up.company_id AND pp.position_id=up.position_id
                JOIN sys_permission p ON p.id=pp.permission_id AND p.status='ENABLED' AND p.deleted_at IS NULL
                WHERE up.company_id=? AND up.user_id=? AND up.status='ENABLED' AND up.deleted_at IS NULL
                ORDER BY pp.permission_id
                """, Long.class, companyId, userId);
        List<Long> directIds = jdbcTemplate.queryForList("""
                SELECT up.permission_id FROM sys_user_permission up
                JOIN sys_permission p ON p.id=up.permission_id AND p.status='ENABLED' AND p.deleted_at IS NULL
                WHERE up.company_id=? AND up.user_id=? ORDER BY up.permission_id
                """, Long.class, companyId, userId);
        List<Long> effectiveIds = java.util.stream.Stream.concat(positionIds.stream(), directIds.stream())
                .distinct().sorted().toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("positionId", userPositionId(companyId, userId));
        result.put("positionPermissionIds", positionIds);
        result.put("directPermissionIds", directIds);
        result.put("effectivePermissionIds", effectiveIds);
        return result;
    }

    @Transactional
    public void replaceUserPermissions(ManagementUser actor, long userId, UserPermissions body) {
        requirePermissionAdministrator(actor);
        long companyId = userCompany(userId);
        resolveCompany(actor, companyId);
        if (isCompanyAdmin(userId, companyId)) {
            throw badRequest("公司管理员拥有全部权限，无需配置用户权限");
        }
        List<Long> directIds = body == null || body.directPermissionIds() == null
                ? List.of() : body.directPermissionIds().stream().distinct().toList();
        for (Long permissionId : directIds) {
            if (count("SELECT COUNT(*) FROM sys_permission WHERE id=? AND status='ENABLED' AND deleted_at IS NULL", permissionId) == 0) {
                throw badRequest("权限节点不存在或已停用");
            }
        }
        List<Long> inheritedIds = jdbcTemplate.queryForList("""
                SELECT pp.permission_id FROM sys_user_position up
                JOIN sys_position_permission pp ON pp.company_id=up.company_id AND pp.position_id=up.position_id
                WHERE up.company_id=? AND up.user_id=? AND up.status='ENABLED' AND up.deleted_at IS NULL
                """, Long.class, companyId, userId);
        List<Long> storedIds = directIds.stream().filter(id -> !inheritedIds.contains(id)).toList();
        jdbcTemplate.update("DELETE FROM sys_user_permission WHERE company_id=? AND user_id=?", companyId, userId);
        for (Long permissionId : storedIds) {
            jdbcTemplate.update("""
                    INSERT INTO sys_user_permission (company_id,user_id,permission_id,created_by)
                    VALUES (?,?,?,?)
                    """, companyId, userId, permissionId, actor.id());
        }
        jdbcTemplate.update("UPDATE sys_user SET auth_version=auth_version+1 WHERE id=?", userId);
        audit(actor, companyId, "USER", "SET_USER_PERMISSION", userId);
    }

    private void moveOrganization(long companyId, long id, long newParentId) {
        Map<String, Object> org = organization(id);
        ParentOrg newParent = parentOrganization(companyId, newParentId);
        String oldPath = (String) org.get("orgPath");
        if (newParent.path().startsWith(oldPath)) {
            throw badRequest("不能将组织移动到自身或下级组织中");
        }
        int oldLevel = ((Number) org.get("orgLevel")).intValue();
        int delta = newParent.level() + 1 - oldLevel;
        String newPath = newParent.path() + id + "/";
        List<Map<String, Object>> descendants = jdbcTemplate.queryForList("""
                SELECT id, org_path AS orgPath, org_level AS orgLevel
                FROM sys_org_unit
                WHERE company_id = ? AND org_path LIKE ? AND deleted_at IS NULL
                ORDER BY org_level
                """, companyId, oldPath + "%");
        for (Map<String, Object> descendant : descendants) {
            long descendantId = ((Number) descendant.get("id")).longValue();
            String descendantPath = (String) descendant.get("orgPath");
            int descendantLevel = ((Number) descendant.get("orgLevel")).intValue();
            String replacedPath = newPath + descendantPath.substring(oldPath.length());
            jdbcTemplate.update("UPDATE sys_org_unit SET org_path = ?, org_level = ?, updated_at = NOW() WHERE id = ?",
                    replacedPath, descendantLevel + delta, descendantId);
        }
        jdbcTemplate.update("UPDATE sys_org_unit SET parent_id = ? WHERE id = ?", newParentId, id);
    }

    private ParentOrg parentOrganization(long companyId, Long parentId) {
        if (parentId == null) {
            List<ParentOrg> roots = jdbcTemplate.query("""
                    SELECT id, org_path, org_level, status FROM sys_org_unit
                    WHERE company_id = ? AND parent_id IS NULL AND deleted_at IS NULL
                    """, (rs, rowNum) -> new ParentOrg(rs.getLong("id"), rs.getString("org_path"),
                    rs.getInt("org_level"), rs.getString("status")), companyId);
            if (roots.isEmpty()) {
                throw badRequest("公司根组织不存在");
            }
            return roots.get(0);
        }
        List<ParentOrg> values = jdbcTemplate.query("""
                SELECT id, org_path, org_level, status FROM sys_org_unit
                WHERE id = ? AND company_id = ? AND deleted_at IS NULL
                """, (rs, rowNum) -> new ParentOrg(rs.getLong("id"), rs.getString("org_path"),
                rs.getInt("org_level"), rs.getString("status")), parentId, companyId);
        if (values.isEmpty()) {
            throw badRequest("上级组织不存在或不属于当前公司");
        }
        return values.get(0);
    }

    private Map<String, Object> organization(long id) {
        List<Map<String, Object>> values = jdbcTemplate.queryForList("""
                SELECT id, company_id AS companyId, parent_id AS parentId,
                       org_path AS orgPath, org_level AS orgLevel
                FROM sys_org_unit WHERE id = ? AND deleted_at IS NULL
                """, id);
        if (values.isEmpty()) {
            throw notFound("组织不存在");
        }
        return values.get(0);
    }

    private void organizationInCompany(long companyId, Long orgUnitId) {
        if (orgUnitId == null || count("""
                SELECT COUNT(*) FROM sys_org_unit
                WHERE id = ? AND company_id = ? AND status = 'ENABLED' AND deleted_at IS NULL
                """, orgUnitId, companyId) == 0) {
            throw badRequest("组织不存在、已停用或不属于当前公司");
        }
    }

    private void validateManagerPosition(long companyId, long orgUnitId, Long positionId) {
        if (positionId == null) {
            return;
        }
        if (count("""
                SELECT COUNT(*) FROM sys_position
                WHERE id = ? AND company_id = ? AND org_unit_id = ?
                  AND status = 'ENABLED' AND deleted_at IS NULL FOR UPDATE
                """, positionId, companyId, orgUnitId) == 0) {
            throw badRequest("负责人必须选择当前组织下的有效岗位");
        }
    }

    private long positionCompany(long id) {
        List<Long> values = jdbcTemplate.query("SELECT company_id FROM sys_position WHERE id = ? AND deleted_at IS NULL",
                (rs, rowNum) -> rs.getLong(1), id);
        if (values.isEmpty()) {
            throw notFound("岗位不存在");
        }
        return values.get(0);
    }

    private long userCompany(long id) {
        List<Long> values = jdbcTemplate.query("""
                SELECT company_id FROM sys_user_company
                WHERE user_id = ? AND status = 'ENABLED' AND deleted_at IS NULL ORDER BY id LIMIT 1
                """, (rs, rowNum) -> rs.getLong(1), id);
        if (values.isEmpty()) {
            throw notFound("用户不属于任何有效公司");
        }
        return values.get(0);
    }

    private boolean isCompanyAdmin(long userId, long companyId) {
        return count("""
                SELECT COUNT(*) FROM sys_user_company
                WHERE user_id = ? AND company_id = ? AND is_company_admin = 1
                  AND status = 'ENABLED' AND deleted_at IS NULL
                """, userId, companyId) > 0;
    }

    private Long userPositionId(long companyId, long userId) {
        List<Long> values = jdbcTemplate.queryForList("""
                SELECT position_id FROM sys_user_position
                WHERE company_id=? AND user_id=? AND status='ENABLED' AND deleted_at IS NULL
                """, Long.class, companyId, userId);
        return values.isEmpty() ? null : values.get(0);
    }

    private void requireAnotherCompanyAdmin(long companyId, long excludedUserId) {
        if (!hasOtherCompanyAdmin(companyId,excludedUserId)) throw badRequest("每家公司必须至少保留一个启用的公司管理员");
    }
    public boolean hasOtherCompanyAdmin(long companyId,long excludedUserId) {
        return count("""
                SELECT COUNT(*) FROM sys_user_company uc
                JOIN sys_user u ON u.id = uc.user_id AND u.status = 'ENABLED' AND u.deleted_at IS NULL
                WHERE uc.company_id = ? AND uc.user_id <> ? AND uc.is_company_admin = 1
                  AND uc.status = 'ENABLED' AND uc.deleted_at IS NULL
                """, companyId, excludedUserId) > 0;
    }

    private void createRootOrganization(long companyId, String companyCode, String companyName, long actorId) {
        long id = insertAndReturnId("""
                INSERT INTO sys_org_unit
                    (company_id, parent_id, org_code, org_name, org_path, org_level, status, created_by)
                VALUES (?, NULL, ?, ?, '/', 1, 'ENABLED', ?)
                """, companyId, "ORG-" + companyCode + "-ROOT", companyName, actorId);
        jdbcTemplate.update("UPDATE sys_org_unit SET org_path = ? WHERE id = ?", "/" + id + "/", id);
    }

    private long insertAndReturnId(String sql, Object... args) {
        GeneratedKeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int index = 0; index < args.length; index++) {
                statement.setObject(index + 1, args[index]);
            }
            return statement;
        }, keyHolder);
        if (keyHolder.getKey() == null) {
            throw new IllegalStateException("数据库未返回新增记录ID");
        }
        return keyHolder.getKey().longValue();
    }

    private long resolveCompany(ManagementUser actor, Long requestedCompanyId) {
        if (isPlatform(actor)) {
            if (requestedCompanyId == null) {
                throw badRequest("平台管理员必须指定公司");
            }
            if (count("SELECT COUNT(*) FROM sys_company WHERE id = ? AND deleted_at IS NULL", requestedCompanyId) == 0) {
                throw notFound("公司不存在");
            }
            return requestedCompanyId;
        }
        if (actor.companyId() == null) {
            throw new ManagementException(HttpStatus.FORBIDDEN, "当前账号没有有效公司");
        }
        if (requestedCompanyId != null && !actor.companyId().equals(requestedCompanyId)) {
            throw new ManagementException(HttpStatus.FORBIDDEN, "不能访问其他公司的数据");
        }
        return actor.companyId();
    }

    private void requireManager(ManagementUser actor, String permission) {
        if (isPlatform(actor) || actor.roles().contains("COMPANY_ADMIN")
                || actor.permissions().contains("*") || actor.permissions().contains(permission)) {
            return;
        }
        throw new ManagementException(HttpStatus.FORBIDDEN, "没有执行该操作的权限");
    }

    private void requirePermissionAdministrator(ManagementUser actor) {
        if (isPlatform(actor) || actor.roles().contains("COMPANY_ADMIN")) {
            return;
        }
        throw new ManagementException(HttpStatus.FORBIDDEN, "仅平台管理员或公司管理员可以配置用户权限");
    }

    private void requirePlatform(ManagementUser actor) {
        if (!isPlatform(actor)) {
            throw new ManagementException(HttpStatus.FORBIDDEN, "仅平台管理员可以执行该操作");
        }
    }

    private boolean isPlatform(ManagementUser actor) {
        return actor.roles().contains("PLATFORM_ADMIN");
    }

    private void incrementCompanyAuthVersion(long companyId) {
        jdbcTemplate.update("UPDATE sys_company SET auth_version = auth_version + 1 WHERE id = ?", companyId);
    }

    private String companyCode(long companyId) {
        String code = jdbcTemplate.queryForObject(
                "SELECT company_code FROM sys_company WHERE id = ? AND deleted_at IS NULL", String.class, companyId);
        if (code == null) {
            throw notFound("公司不存在");
        }
        return code;
    }

    private void audit(ManagementUser actor, Long companyId, String targetType, String operation, long targetId) {
        jdbcTemplate.update("""
                INSERT INTO sys_operation_log
                    (company_id, user_id, username, module_code, operation_type, target_type, target_id)
                VALUES (?, ?, ?, 'SYSTEM', ?, ?, ?)
                """, companyId, actor.id(), actor.username(), operation, targetType, String.valueOf(targetId));
    }

    private int count(String sql, Object... args) {
        Integer result = jdbcTemplate.queryForObject(sql, Integer.class, args);
        return result == null ? 0 : result;
    }

    private void requireUpdated(int changed) {
        if (changed == 0) {
            throw new ManagementException(HttpStatus.CONFLICT, "数据已被其他用户修改，请刷新后重试");
        }
    }

    String generateCompanyCode(long companyId) {
        return "COMP" + String.format(Locale.ROOT, "%08d", companyId);
    }

    private String required(String value, String label) {
        if (value == null || value.isBlank()) {
            throw badRequest(label + "不能为空");
        }
        return value.trim();
    }

    private String trim(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    Long asNullableLong(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        throw new IllegalArgumentException("数据库数值类型无法转换为Long: " + value.getClass().getName());
    }

    String normalizeContactPhone(String value) {
        String phone = trim(value);
        if (phone == null) {
            return null;
        }
        int digitCount = 0;
        int parenthesisBalance = 0;
        boolean validParentheses = true;
        for (int index = 0; index < phone.length(); index++) {
            char character = phone.charAt(index);
            if (character >= '0' && character <= '9') {
                digitCount++;
            } else if (character == '(') {
                parenthesisBalance++;
                validParentheses &= parenthesisBalance == 1;
            } else if (character == ')') {
                parenthesisBalance--;
                validParentheses &= parenthesisBalance >= 0;
            }
        }
        int plusIndex = phone.indexOf('+');
        boolean validPlus = plusIndex < 0 || (plusIndex == 0 && phone.lastIndexOf('+') == 0);
        char firstCharacter = phone.charAt(0);
        char lastCharacter = phone.charAt(phone.length() - 1);
        boolean validBoundary = firstCharacter == '+' || firstCharacter == '('
                || (firstCharacter >= '0' && firstCharacter <= '9');
        validBoundary &= lastCharacter == ')'
                || (lastCharacter >= '0' && lastCharacter <= '9');
        if (phone.length() < 5 || phone.length() > 32
                || !CONTACT_PHONE_CHARACTERS.matcher(phone).matches()
                || digitCount < 5 || digitCount > 20
                || !validPlus || !validBoundary || !validParentheses || parenthesisBalance != 0) {
            throw badRequest("联系电话格式不正确，可填写国际号码、座机或手机号");
        }
        return phone;
    }

    private String status(String value) {
        String normalized = value == null || value.isBlank() ? "ENABLED" : value.toUpperCase(Locale.ROOT);
        if (!List.of("ENABLED", "DISABLED").contains(normalized)) {
            throw badRequest("状态只能为ENABLED或DISABLED");
        }
        return normalized;
    }

    private void validatePassword(String password) {
        try {
            PasswordPolicy.validate(password);
        } catch (IllegalArgumentException exception) {
            throw badRequest(exception.getMessage());
        }
    }

    private ManagementException badRequest(String message) {
        return new ManagementException(HttpStatus.BAD_REQUEST, message);
    }

    private ManagementException notFound(String message) {
        return new ManagementException(HttpStatus.NOT_FOUND, message);
    }

    private record ParentOrg(long id, String path, int level, String status) {
    }
}
