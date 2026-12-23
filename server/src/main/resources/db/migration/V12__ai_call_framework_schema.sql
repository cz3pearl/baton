-- 步骤 4.5：AI 调用结果缓存表 ai_cache 与调用记录表 ai_call_log 框架列扩展
-- 依据：元逻辑规范 一、3，第六部分（原则 1–6），库表设计原则 R7

CREATE TABLE ai_cache (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    fingerprint CHAR(64) NOT NULL COMMENT 'SHA-256十六进制小写指纹(调用种类+提示词版本+模型实例+去实例标识规范化固定输入)',
    call_kind VARCHAR(32) NOT NULL COMMENT 'AI调用种类(六)',
    prompt_version VARCHAR(32) NOT NULL COMMENT '提示词模板版本',
    model_instance VARCHAR(64) NOT NULL COMMENT '模型调用实例标识(ai_model_instance.instance_key 或 fake-default)',
    canonical_input_json LONGTEXT NOT NULL COMMENT '剥离实例标识后的规范化固定输入JSON(六)',
    response_json LONGTEXT NOT NULL COMMENT '通过严格格式校验的规范化JSON输出(六)',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '首次缓存时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_ai_cache_fingerprint UNIQUE (fingerprint)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI调用结果缓存(六，计划4.5)：仅存储格式校验通过的输出，只增不改';

ALTER TABLE ai_call_log ADD COLUMN call_kind VARCHAR(32) NULL COMMENT 'AI调用种类(六)；直调调试为空';
ALTER TABLE ai_call_log ADD COLUMN prompt_version VARCHAR(32) NULL COMMENT '提示词模板版本；直调调试为空';
ALTER TABLE ai_call_log ADD COLUMN fingerprint CHAR(64) NULL COMMENT '固定输入SHA-256缓存指纹；直调调试为空';
ALTER TABLE ai_call_log ADD COLUMN cache_hit TINYINT NOT NULL DEFAULT 0 COMMENT '是否命中缓存(六): 1命中, 0未命中';
ALTER TABLE ai_call_log ADD COLUMN execution_id BIGINT NULL COMMENT '关联执行(run_execution.id)；无关联执行或直调为空';
ALTER TABLE ai_call_log ADD COLUMN instance_position VARCHAR(512) NULL COMMENT '调用关联的实例位置(一、3)；无关联位置或直调为空';
ALTER TABLE ai_call_log ADD CONSTRAINT fk_ai_call_log_execution FOREIGN KEY (execution_id) REFERENCES run_execution (id);
ALTER TABLE ai_call_log ADD CONSTRAINT chk_ai_call_log_framework CHECK (
    (call_kind IS NULL AND prompt_version IS NULL AND fingerprint IS NULL AND cache_hit = 0 AND execution_id IS NULL AND instance_position IS NULL)
    OR (call_kind IS NOT NULL AND prompt_version IS NOT NULL AND fingerprint IS NOT NULL AND cache_hit IN (0, 1))
);
CREATE INDEX idx_ai_call_log_fingerprint ON ai_call_log (fingerprint);
CREATE INDEX idx_ai_call_log_execution_id ON ai_call_log (execution_id);
