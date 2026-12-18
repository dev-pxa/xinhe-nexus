-- One current draft per task. The message journal remains immutable for idempotent replies.
CREATE TABLE ai_task_draft (
 task_id CHAR(36) PRIMARY KEY, conversation_id CHAR(36) NOT NULL,
 company_id BIGINT NOT NULL,user_id BIGINT NOT NULL, message_id CHAR(36) NOT NULL UNIQUE,
 tool_name VARCHAR(60) NOT NULL, status VARCHAR(24) NOT NULL,
 revision BIGINT NOT NULL DEFAULT 1, draft_json JSON NOT NULL, input_json JSON NULL,
 confirmation_expires_at TIMESTAMP(3) NOT NULL,
 created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
 INDEX active_drafts(conversation_id,user_id,company_id,updated_at),
 FOREIGN KEY(conversation_id) REFERENCES ai_conversation(id) ON DELETE CASCADE
) COMMENT='会话内未完成的办理任务，含分步进度与暂存表单';
INSERT INTO ai_task_draft(task_id,conversation_id,company_id,user_id,message_id,tool_name,status,draft_json,confirmation_expires_at,created_at)
SELECT task,conversation_id,company_id,user_id,id,tool,'EDITING',draft_json,DATE_ADD(created_at,INTERVAL 30 MINUTE),created_at
FROM (SELECT m.body_json->>'$.taskId' task,m.conversation_id,c.company_id,c.user_id,m.id,
      m.draft_json->>'$.tool' tool,m.draft_json,m.created_at,m.body_json,
      ROW_NUMBER() OVER(PARTITION BY m.conversation_id,m.body_json->>'$.taskId' ORDER BY m.seq DESC) rn
      FROM ai_message m JOIN ai_conversation c ON c.id=m.conversation_id WHERE m.role_name='assistant') latest
WHERE rn=1 AND draft_json IS NOT NULL AND task IS NOT NULL AND tool IS NOT NULL
 AND JSON_UNQUOTE(JSON_EXTRACT(body_json,'$.card.intent'))='operation';
