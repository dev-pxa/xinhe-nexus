ALTER TABLE sys_user
    MODIFY username VARCHAR(64) NULL COMMENT '保留的管理员账号名称',
    ADD COLUMN username_login_enabled TINYINT(1) NOT NULL DEFAULT 0;

UPDATE sys_user SET username_login_enabled=1
WHERE username IN ('root','admin') AND deleted_at IS NULL;

UPDATE sys_user u JOIN sys_user_company uc ON uc.user_id=u.id AND uc.is_company_admin=1 AND uc.deleted_at IS NULL
JOIN sys_company c ON c.id=uc.company_id AND c.company_code=u.username
SET u.username_login_enabled=1 WHERE u.deleted_at IS NULL;

ALTER TABLE sys_operation_log MODIFY username VARCHAR(64) NULL COMMENT '管理员账号名称快照';

ALTER TABLE hr_employee_profile
    MODIFY invitation_id BIGINT UNSIGNED NULL,
    ADD COLUMN source_profile_id BIGINT UNSIGNED NULL COMMENT '跨公司开户所复制的档案',
    ADD CONSTRAINT chk_hr_profile_source CHECK (invitation_id IS NOT NULL OR source_profile_id IS NOT NULL);
