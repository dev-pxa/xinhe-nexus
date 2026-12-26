-- Recipients double as a transactional outbox. No link exists before final approval.
CREATE TABLE approval_cc_recipient (
    company_id BIGINT UNSIGNED NOT NULL COMMENT '申请所属公司',
    kind VARCHAR(16) NOT NULL COMMENT '业务类型',
    document_id BIGINT UNSIGNED NOT NULL COMMENT '单据 ID',
    revision INT NOT NULL COMMENT '申请提交轮次或提交时版本',
    recipient BIGINT UNSIGNED NOT NULL COMMENT '抄送账号',
    applicant BIGINT UNSIGNED NOT NULL COMMENT '申请账号',
    active BOOLEAN NOT NULL DEFAULT TRUE COMMENT '当前名单',
    status VARCHAR(16) NOT NULL DEFAULT 'SELECTED' COMMENT '选择或发送状态',
    ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin COMMENT '收件人专属只读引用',
    approved_at DATETIME(3) COMMENT '终审通过时间',
    attempts INT NOT NULL DEFAULT 0 COMMENT '发送尝试次数',
    next_attempt DATETIME(3) COMMENT '下次调度时间或发送超时点',
    PRIMARY KEY(company_id,kind,document_id,revision,recipient),
    UNIQUE KEY uq_cc_ref(ref),
    KEY ix_cc_jobs(status,next_attempt),
    KEY ix_cc_owner(company_id,kind,applicant,active)
) COMMENT='申请抄送名单和飞书发送任务';
