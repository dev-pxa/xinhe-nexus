CREATE TABLE ai_model_profile (
 id CHAR(36) PRIMARY KEY, provider VARCHAR(48) NOT NULL, base_url VARCHAR(512),
 key_cipher TEXT, model_name VARCHAR(64) NOT NULL, revision INT NOT NULL,
 created_at DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3), retired BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE TABLE ai_model_price (
 profile_id CHAR(36) NOT NULL, revision INT NOT NULL,
 input_price DECIMAL(16,8) NOT NULL, output_price DECIMAL(16,8) NOT NULL,
 cache_price DECIMAL(16,8) NOT NULL, effective_at DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3),
 updated_by BIGINT, PRIMARY KEY (profile_id,revision)
);
INSERT INTO ai_model_profile(id,provider,model_name,revision) VALUES
 ('default37','阿里云百炼','qwen3.7-flash',1),('default38','阿里云百炼','qwen3.8-flash',1);
INSERT INTO ai_model_price(profile_id,revision,input_price,output_price,cache_price)
 VALUES ('default37',1,0.2,0.8,0.04),('default38',1,0.8,2.7,0.1);
ALTER TABLE ai_model_setting ADD profile_id CHAR(36);
UPDATE ai_model_setting SET profile_id=IF(model_id='qwen3.8-flash','default38','default37') WHERE id=1;

-- Immutable charge inputs. Deliberately independent of message and conversation deletion.
CREATE TABLE ai_usage (
 id CHAR(36) PRIMARY KEY, run_id CHAR(36) NOT NULL, task_id CHAR(36) NOT NULL,
 occurred DATETIME(3) NOT NULL, company_id BIGINT NOT NULL, company_name VARCHAR(128) NOT NULL,
 dept_id BIGINT NOT NULL, dept_name VARCHAR(128) NOT NULL, user_id BIGINT NOT NULL, user_name VARCHAR(128) NOT NULL,
 action_name VARCHAR(128) NOT NULL, device VARCHAR(16) NOT NULL,
 profile_id CHAR(36) NOT NULL, provider VARCHAR(48) NOT NULL, model_name VARCHAR(64) NOT NULL, revision INT NOT NULL,
 input_price DECIMAL(16,8) NOT NULL, output_price DECIMAL(16,8) NOT NULL, cache_price DECIMAL(16,8) NOT NULL,
 input_tokens BIGINT, output_tokens BIGINT, cache_tokens BIGINT, fee DECIMAL(30,14), savings DECIMAL(30,14),
 duration_ms BIGINT NOT NULL, result VARCHAR(32) NOT NULL, retry BOOLEAN NOT NULL DEFAULT FALSE,
 INDEX company_time(company_id,occurred), INDEX global_time(occurred), INDEX task_usage(task_id,company_id), INDEX run_usage(run_id)
);
CREATE TABLE ai_budget (
 scope_id BIGINT PRIMARY KEY, monthly_limit DECIMAL(16,2) NOT NULL, warn_percent INT NOT NULL,
 updated_by BIGINT NOT NULL, updated_at DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
);
