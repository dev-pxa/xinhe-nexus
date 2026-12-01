CREATE TABLE approval_reference (
    ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    company_id BIGINT UNSIGNED NOT NULL,
    kind VARCHAR(16) NOT NULL,
    document_id BIGINT UNSIGNED NOT NULL,
    revision INT NOT NULL,
    node VARCHAR(32) NOT NULL,
    purpose VARCHAR(12) NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uq_approval_reference(company_id,kind,document_id,revision,node,purpose)
);
