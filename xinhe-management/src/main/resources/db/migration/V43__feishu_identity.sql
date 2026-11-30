CREATE TABLE sys_feishu_identity (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    app_id VARCHAR(100) NOT NULL,
    tenant_key VARCHAR(100) NOT NULL,
    open_id VARCHAR(128) NOT NULL,
    feishu_name VARCHAR(255) NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    identity_group BIGINT UNSIGNED NOT NULL,
    bound_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_feishu_subject (app_id, tenant_key, open_id),
    UNIQUE KEY uk_feishu_account (app_id, tenant_key, user_id),
    UNIQUE KEY uk_feishu_group (app_id, tenant_key, identity_group)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
