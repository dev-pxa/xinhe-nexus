-- V43 rows keep their app-scoped identifiers until a verified OAuth response
-- supplies both the original open_id and the tenant-wide user_id.
ALTER TABLE sys_feishu_identity
    MODIFY app_id VARCHAR(100) NULL,
    MODIFY open_id VARCHAR(128) NULL,
    ADD COLUMN feishu_user_id VARCHAR(128) NULL,
    DROP INDEX uk_feishu_account,
    DROP INDEX uk_feishu_group,
    ADD UNIQUE KEY uk_feishu_tenant_user (tenant_key, feishu_user_id),
    ADD UNIQUE KEY uk_feishu_tenant_account (tenant_key, user_id),
    ADD UNIQUE KEY uk_feishu_tenant_group (tenant_key, identity_group),
    ADD CONSTRAINT ck_feishu_identity_format CHECK (
        (feishu_user_id IS NULL AND app_id IS NOT NULL AND open_id IS NOT NULL)
        OR (feishu_user_id IS NOT NULL AND app_id IS NULL AND open_id IS NULL)
    );
