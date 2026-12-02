ALTER TABLE crm_weekly_plan_item
    ADD COLUMN plan_name VARCHAR(120) NULL COMMENT '计划名称，旧版计划项可为空',
    ADD COLUMN priority VARCHAR(20) NULL COMMENT '计划级别',
    ADD COLUMN assignee_user_id BIGINT UNSIGNED NULL COMMENT '负责人指派给的员工，表头归属人保留为指派人',
    ADD KEY idx_crm_weekly_plan_assignee (company_id, assignee_user_id, deleted_at);

INSERT INTO crm_daily_plan_carryover_policy (id, start_date)
SELECT 2, DATE_SUB(business_date, INTERVAL WEEKDAY(business_date) DAY)
FROM (SELECT DATE(DATE_ADD(UTC_TIMESTAMP(), INTERVAL 8 HOUR)) AS business_date) rollout;
