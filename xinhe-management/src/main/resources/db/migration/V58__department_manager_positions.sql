CREATE TABLE sys_org_manager_position (
    company_id BIGINT UNSIGNED NOT NULL,
    org_unit_id BIGINT UNSIGNED NOT NULL,
    position_id BIGINT UNSIGNED NOT NULL,
    created_by BIGINT UNSIGNED NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (company_id,org_unit_id,position_id),
    KEY idx_manager_position (company_id,position_id)
);
INSERT INTO sys_org_manager_position(company_id,org_unit_id,position_id)
SELECT o.company_id,o.id,p.id FROM sys_org_unit o JOIN sys_position p
 ON p.company_id=o.company_id AND p.org_unit_id=o.id AND p.id=o.manager_position_id
WHERE o.deleted_at IS NULL AND p.deleted_at IS NULL;

-- Keep legacy single-position writers readable during migration.
CREATE VIEW org_manager_jobs AS
 SELECT company_id,org_unit_id,position_id FROM sys_org_manager_position
 UNION
 SELECT company_id,id,manager_position_id FROM sys_org_unit WHERE manager_position_id IS NOT NULL;

CREATE VIEW org_active_manager AS
 SELECT o.company_id,o.id org_unit_id,m.user_id,m.position_id,u.display_name,uc.is_company_admin
 FROM (
   SELECT o.company_id,o.id org_unit_id,o.manager_user_id user_id,NULL position_id
   FROM sys_org_unit o WHERE o.manager_user_id IS NOT NULL
   UNION ALL
   SELECT j.company_id,j.org_unit_id,up.user_id,j.position_id
   FROM org_manager_jobs j
   JOIN sys_position p ON p.company_id=j.company_id AND p.org_unit_id=j.org_unit_id AND p.id=j.position_id
       AND p.status='ENABLED' AND p.deleted_at IS NULL
   JOIN sys_user_position up ON up.company_id=j.company_id AND up.position_id=j.position_id
       AND up.status='ENABLED' AND up.deleted_at IS NULL
 ) m
 JOIN sys_org_unit o ON o.company_id=m.company_id AND o.id=m.org_unit_id
 JOIN sys_user_company uc ON uc.company_id=m.company_id AND uc.user_id=m.user_id
 JOIN sys_user u ON u.id=m.user_id
 WHERE o.status='ENABLED' AND o.deleted_at IS NULL AND uc.status='ENABLED' AND uc.deleted_at IS NULL
 AND u.status='ENABLED' AND u.deleted_at IS NULL
 AND NOT EXISTS (SELECT 1 FROM sys_org_unit parent WHERE parent.company_id=o.company_id
     AND o.org_path LIKE CONCAT(parent.org_path,'%') AND (parent.status<>'ENABLED' OR parent.deleted_at IS NOT NULL));

-- One snapshot per submission. Decisions remain on the original, locked business document.
CREATE TABLE org_review_candidate (
 company_id BIGINT UNSIGNED NOT NULL,
 kind VARCHAR(16) NOT NULL,
 document_id BIGINT UNSIGNED NOT NULL,
 reviewer_id BIGINT UNSIGNED NOT NULL,
 applicant_id BIGINT UNSIGNED NOT NULL,
 org_unit_id BIGINT UNSIGNED NOT NULL,
 reviewer_name VARCHAR(128) NOT NULL,
 required_permission VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL,
 created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
 PRIMARY KEY(company_id,kind,document_id,reviewer_id),
 KEY idx_reviewer_inbox(company_id,reviewer_id,kind,document_id)
);
CREATE VIEW org_live_reviewer AS
 SELECT c.* FROM org_review_candidate c
 WHERE c.reviewer_id<>c.applicant_id
 AND EXISTS(SELECT 1 FROM org_active_manager m
   WHERE m.company_id=c.company_id AND m.org_unit_id=c.org_unit_id AND m.user_id=c.reviewer_id
   AND (c.required_permission IS NULL OR m.is_company_admin=1
     OR EXISTS (SELECT 1 FROM sys_user_permission d JOIN sys_permission sp ON sp.id=d.permission_id
       WHERE d.company_id=m.company_id AND d.user_id=m.user_id
       AND sp.permission_code IN (c.required_permission,'*') AND sp.status='ENABLED' AND sp.deleted_at IS NULL)
     OR EXISTS (SELECT 1 FROM sys_user_position up
       JOIN sys_position p ON p.company_id=up.company_id AND p.id=up.position_id AND p.status='ENABLED' AND p.deleted_at IS NULL
       JOIN sys_position_permission pp ON pp.company_id=p.company_id AND pp.position_id=p.id
       JOIN sys_permission sp ON sp.id=pp.permission_id
       WHERE up.company_id=m.company_id AND up.user_id=m.user_id AND up.status='ENABLED' AND up.deleted_at IS NULL
         AND sp.permission_code IN (c.required_permission,'*') AND sp.status='ENABLED' AND sp.deleted_at IS NULL)))
 AND NOT EXISTS(SELECT 1 FROM org_active_manager own WHERE own.company_id=c.company_id
   AND own.org_unit_id=c.org_unit_id AND own.user_id=c.applicant_id);
ALTER TABLE oa_attendance_leave_request MODIFY manager_name TEXT NOT NULL;
ALTER TABLE oa_expense_approval_node MODIFY reviewer_name_snapshot TEXT NULL;
