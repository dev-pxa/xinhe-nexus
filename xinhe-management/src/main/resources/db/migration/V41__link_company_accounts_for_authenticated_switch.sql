ALTER TABLE sys_user
    ADD COLUMN account_link_id BIGINT UNSIGNED NULL COMMENT '平台核实的跨公司登录身份',
    ADD KEY idx_user_account_link (account_link_id);

-- Older accounts have verifiable lineage when a profile was copied.
CREATE TEMPORARY TABLE tmp_account_link AS
WITH RECURSIVE lineage AS (
    SELECT child.user_id AS account_id, parent.id AS parent_profile_id, parent.user_id AS ancestor_id
    FROM hr_employee_profile child
    JOIN hr_employee_profile parent ON parent.id = child.source_profile_id AND parent.user_id < child.user_id
    UNION ALL
    SELECT lineage.account_id, parent.id, parent.user_id
    FROM lineage
    JOIN hr_employee_profile child ON child.id = lineage.parent_profile_id
    JOIN hr_employee_profile parent ON parent.id = child.source_profile_id AND parent.user_id < child.user_id
),
roots AS (
    SELECT account_id, MIN(ancestor_id) AS link_id FROM lineage GROUP BY account_id
)
SELECT account_id, link_id FROM roots
UNION
SELECT link_id, link_id FROM roots;

UPDATE sys_user u JOIN tmp_account_link link ON link.account_id = u.id
SET u.account_link_id = link.link_id
WHERE u.user_type = 'COMPANY_USER';

DROP TEMPORARY TABLE tmp_account_link;
