CREATE TABLE approval_reminder_delivery (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    company_id BIGINT UNSIGNED NOT NULL,
    kind VARCHAR(16) NOT NULL,
    document_id BIGINT UNSIGNED NOT NULL,
    revision INT NOT NULL,
    node VARCHAR(32) NOT NULL,
    attempt CHAR(36) CHARACTER SET ascii NOT NULL,
    trigger_type VARCHAR(16) NOT NULL,
    recipient BIGINT UNSIGNED NOT NULL,
    recipient_name VARCHAR(255) NOT NULL,
    status VARCHAR(24) NOT NULL,
    started_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uq_reminder_recipient(attempt,recipient),
    KEY ix_reminder_document(company_id,kind,document_id,id)
);
