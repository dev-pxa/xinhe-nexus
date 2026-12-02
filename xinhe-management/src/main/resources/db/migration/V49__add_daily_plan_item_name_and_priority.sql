ALTER TABLE crm_daily_plan_item
    ADD COLUMN plan_name VARCHAR(120) NULL COMMENT '计划名称，历史计划可从原有内容取摘要',
    ADD COLUMN priority VARCHAR(24) NULL COMMENT '计划级别，未设置时为空';
