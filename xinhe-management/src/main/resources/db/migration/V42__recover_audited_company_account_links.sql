-- Before V41, accounts copied without an employee profile had only a creation audit.
-- Recover a link only when that audit and the copied credential identify one source.
CREATE TEMPORARY TABLE tmp_audited_account_links AS
SELECT target.id AS target_id, MIN(source.id) AS source_id
FROM sys_operation_log audit
JOIN sys_user target ON CAST(audit.target_id AS BINARY)=CAST(target.id AS BINARY)
    AND target.user_type='COMPANY_USER' AND target.deleted_at IS NULL
    AND target.account_link_id IS NULL AND target.phone REGEXP '^1[3-9][0-9]{9}$'
JOIN sys_user_company target_membership ON target_membership.user_id=target.id
    AND target_membership.company_id=audit.company_id AND target_membership.deleted_at IS NULL
JOIN sys_user source ON source.phone=target.phone AND BINARY source.password_hash=BINARY target.password_hash
    AND source.id<target.id AND source.user_type='COMPANY_USER' AND source.deleted_at IS NULL
JOIN sys_user_company source_membership ON source_membership.user_id=source.id
    AND source_membership.company_id<>target_membership.company_id AND source_membership.deleted_at IS NULL
WHERE audit.target_type='USER' AND audit.operation_type='ADD_COMPANY_ACCOUNT'
  AND NOT EXISTS (
      SELECT 1 FROM sys_operation_log earlier
      WHERE earlier.target_type='USER' AND earlier.operation_type='ADD_COMPANY_ACCOUNT'
        AND CAST(earlier.target_id AS BINARY)=CAST(source.id AS BINARY)
  )
GROUP BY target.id
HAVING COUNT(DISTINCT source.id)=1;

UPDATE sys_user source JOIN tmp_audited_account_links link ON link.source_id=source.id
SET source.account_link_id=COALESCE(source.account_link_id, source.id);

UPDATE sys_user target
JOIN tmp_audited_account_links link ON link.target_id=target.id
JOIN sys_user source ON source.id=link.source_id
SET target.account_link_id=source.account_link_id
WHERE target.account_link_id IS NULL;

DROP TEMPORARY TABLE tmp_audited_account_links;
