CREATE TABLE crm_daily_plan_carryover_policy (
    id TINYINT UNSIGNED NOT NULL PRIMARY KEY,
    start_date DATE NOT NULL COMMENT '启用自动顺延的北京时间日期'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='每日计划自动顺延启用日期';

INSERT INTO crm_daily_plan_carryover_policy (id, start_date)
VALUES (1, DATE(DATE_ADD(UTC_TIMESTAMP(), INTERVAL 8 HOUR)));
