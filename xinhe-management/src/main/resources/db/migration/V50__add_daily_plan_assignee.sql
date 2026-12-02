ALTER TABLE crm_daily_plan_item
    ADD COLUMN assignee_user_id BIGINT UNSIGNED NULL COMMENT '负责人指派给的员工，表头归属人保留为指派人',
    ADD KEY idx_crm_daily_plan_assignee (company_id, assignee_user_id, deleted_at);
