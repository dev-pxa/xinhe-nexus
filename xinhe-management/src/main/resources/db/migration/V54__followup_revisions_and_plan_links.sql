-- Corrections are full snapshots. Link each to its original communication.
ALTER TABLE crm_follow_up ADD INDEX idx_followup_revision(company_id, correction_of_id, id);

CREATE TABLE crm_follow_up_plan (
    company_id BIGINT UNSIGNED NOT NULL,
    customer_id BIGINT UNSIGNED NOT NULL,
    follow_up_id BIGINT UNSIGNED NULL,
    plan_item_id BIGINT UNSIGNED NOT NULL,
    scheduled_at DATETIME NOT NULL,
    created_by BIGINT UNSIGNED NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY(company_id, plan_item_id),
    KEY idx_follow_plan_source(company_id, customer_id, follow_up_id)
);
