CREATE TABLE ai_model_setting (
  id TINYINT PRIMARY KEY, model_id VARCHAR(64) NOT NULL, version INT NOT NULL DEFAULT 1,
  updated_by BIGINT NULL, updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) COMMENT='平台全局助手模型';
INSERT INTO ai_model_setting(id,model_id) VALUES (1,'qwen3.7-flash');

CREATE TABLE ai_conversation (
  id CHAR(36) PRIMARY KEY, user_id BIGINT NOT NULL, company_id BIGINT NOT NULL,
  title VARCHAR(120) NOT NULL, active_run CHAR(36) NULL, active_since DATETIME(3) NULL,
  last_message CHAR(36) NULL, updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  INDEX owner_history(user_id,company_id,updated_at)
) COMMENT='按账号和公司隔离的助手会话';
CREATE TABLE ai_message (
  seq BIGINT AUTO_INCREMENT PRIMARY KEY, id CHAR(36) NOT NULL UNIQUE,
  conversation_id CHAR(36) NOT NULL, request_id VARCHAR(80) NULL, request_hash CHAR(64) NULL,
  model_id VARCHAR(64) NULL, role_name VARCHAR(12) NOT NULL, body_json JSON NOT NULL,
  draft_json JSON NULL, created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY once_only(conversation_id,request_id), INDEX transcript(conversation_id,seq),
  FOREIGN KEY (conversation_id) REFERENCES ai_conversation(id)
) COMMENT='助手消息、业务草稿及幂等回执';
CREATE TABLE ai_run (
  id CHAR(36) PRIMARY KEY, conversation_id CHAR(36) NOT NULL, task_id CHAR(36) NOT NULL,
  model_id VARCHAR(64) NOT NULL, outcome VARCHAR(16) NOT NULL, output_id CHAR(36) NULL,
  FOREIGN KEY (conversation_id) REFERENCES ai_conversation(id)
) COMMENT='助手轮次及可恢复的处理结果';
