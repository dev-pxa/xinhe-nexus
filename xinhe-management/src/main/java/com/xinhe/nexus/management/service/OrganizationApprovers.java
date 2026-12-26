package com.xinhe.nexus.management.service;

import java.util.Map;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** Finds the nearest active superior in the same company, skipping organizations led by the applicant. */
final class OrganizationApprovers {
    private OrganizationApprovers() {}

    static Map<String, Object> applicantDepartment(JdbcTemplate db, long companyId, long applicantId) {
        var rows = db.queryForList("""
                SELECT o.id AS applicantOrgId, o.org_name AS departmentName
                FROM sys_user_position up
                JOIN sys_position p ON p.id=up.position_id AND p.company_id=up.company_id
                    AND p.status='ENABLED' AND p.deleted_at IS NULL
                JOIN sys_org_unit o ON o.id=p.org_unit_id AND o.company_id=p.company_id
                    AND o.status='ENABLED' AND o.deleted_at IS NULL
                WHERE up.company_id=? AND up.user_id=? AND up.status='ENABLED' AND up.deleted_at IS NULL
                ORDER BY o.org_level DESC, up.id LIMIT 1
                """, companyId, applicantId);
        return rows.isEmpty() ? Map.of() : rows.getFirst();
    }

    static Map<String,Object> nearest(JdbcTemplate db,long company,long applicant,String permission) {
        var list=nearestAll(db,company,applicant,permission);
        return list.isEmpty()?null:list.getFirst();
    }

    static List<Map<String,Object>> nearestAll(JdbcTemplate db, long companyId, long applicantId, String permission) {
        var rows = db.queryForList("""
                SELECT department.id AS applicantOrgId,department.org_name AS departmentName,
                       o.id AS orgUnitId,o.org_name AS orgName,manager.user_id AS id,manager.display_name AS name,
                       manager.position_id AS managerPositionId,pos.position_name AS reviewerPositionName,
                       IF(manager.is_company_admin,1,0) AS managerIsAdmin
                FROM sys_user_position up
                JOIN sys_position p ON p.id=up.position_id AND p.company_id=up.company_id
                    AND p.status='ENABLED' AND p.deleted_at IS NULL
                JOIN sys_org_unit department ON department.id=p.org_unit_id AND department.company_id=p.company_id
                    AND department.status='ENABLED' AND department.deleted_at IS NULL
                JOIN sys_org_unit o ON o.company_id=department.company_id AND department.org_path LIKE CONCAT(o.org_path,'%')
                JOIN org_active_manager manager ON manager.org_unit_id=o.id AND manager.company_id=o.company_id
                LEFT JOIN sys_position pos ON pos.id=manager.position_id AND pos.company_id=o.company_id
                WHERE up.company_id=? AND up.user_id=? AND up.status='ENABLED' AND up.deleted_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM org_active_manager own WHERE own.company_id=o.company_id
                    AND own.org_unit_id=o.id AND own.user_id=up.user_id)
                  AND (? IS NULL OR manager.is_company_admin=1 OR EXISTS (
                      SELECT 1 FROM sys_user_permission direct_permission
                      JOIN sys_permission sp ON sp.id=direct_permission.permission_id
                      WHERE direct_permission.company_id=manager.company_id AND direct_permission.user_id=manager.user_id
                        AND sp.permission_code IN (?, '*') AND sp.status='ENABLED' AND sp.deleted_at IS NULL)
                    OR EXISTS (
                      SELECT 1 FROM sys_user_position role
                      JOIN sys_position rp ON rp.id=role.position_id AND rp.company_id=role.company_id
                        AND rp.status='ENABLED' AND rp.deleted_at IS NULL
                      JOIN sys_position_permission pp ON pp.position_id=rp.id AND pp.company_id=rp.company_id
                      JOIN sys_permission sp ON sp.id=pp.permission_id AND sp.status='ENABLED' AND sp.deleted_at IS NULL
                      WHERE role.company_id=manager.company_id AND role.user_id=manager.user_id
                        AND role.status='ENABLED' AND role.deleted_at IS NULL AND sp.permission_code IN (?, '*')))
                ORDER BY o.org_level DESC,o.id,manager.user_id,manager.position_id
                """, companyId,applicantId,permission,permission,permission);
        var distinct = new java.util.LinkedHashMap<Object,Map<String,Object>>();
        for (var row : rows) {
            if (!row.get("orgUnitId").equals(rows.getFirst().get("orgUnitId"))) break;
            distinct.put(row.get("id"),row);
        }
        return List.copyOf(distinct.values());
    }

    static String names(List<Map<String,Object>> people) {
        return people.stream().map(m -> String.valueOf(m.get("name"))).collect(java.util.stream.Collectors.joining("、"))
                + (people.size()>1 ? "（任一人审批）" : "");
    }

    static void snapshot(JdbcTemplate db, long company, String kind, long document, long applicant,
                         List<Map<String,Object>> people, String permission) {
        db.update("DELETE FROM org_review_candidate WHERE company_id=? AND kind=? AND document_id=?",company,kind,document);
        for (var m : people) {
            db.update("""
                    INSERT INTO org_review_candidate(company_id,kind,document_id,applicant_id,org_unit_id,reviewer_id,reviewer_name,required_permission)
                    VALUES (?,?,?,?,?,?,?,?)
                    """,company,kind,document,applicant,m.get("orgUnitId"),m.get("id"),m.get("name"),permission);
        }
    }

    // Only pre-migration records without a snapshot use the original reviewer column.
    static String scope(String kind, String alias, String actor, String legacy) {
        String key = " candidate WHERE candidate.company_id="+alias+".company_id AND candidate.document_id="+alias+".id AND candidate.kind='"+kind+"' ";
        return "(EXISTS(SELECT 1 FROM org_live_reviewer"+key+" AND candidate.reviewer_id="+actor+") OR (NOT EXISTS(SELECT 1 FROM org_review_candidate"
                +key+") AND ("+legacy+")))";
    }

    static boolean accepts(JdbcTemplate db, long company, String kind, long document, long actor, boolean legacy) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT IF(EXISTS(SELECT 1 FROM org_review_candidate WHERE company_id=? AND kind=? AND document_id=?),
                  EXISTS(SELECT 1 FROM org_live_reviewer WHERE company_id=? AND kind=? AND document_id=? AND reviewer_id=?),?)
                """,Boolean.class,company,kind,document,company,kind,document,actor,legacy));
    }
}
