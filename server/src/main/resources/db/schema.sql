CREATE TABLE IF NOT EXISTS ai_provider_config (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    config_key VARCHAR(64) NOT NULL COMMENT '通道配置唯一标识',
    name VARCHAR(128) NOT NULL COMMENT '通道显示名称',
    provider_type VARCHAR(32) NOT NULL COMMENT '协议类型: agy-cli | openai | anthropic | gemini | claude-cli | codex-cli',
    base_url VARCHAR(512) NULL COMMENT 'HTTP接口基础地址(仅HTTP协议使用)',
    api_key VARCHAR(512) NULL COMMENT 'HTTP接口访问密钥(仅HTTP协议使用)',
    command_path VARCHAR(512) NULL COMMENT '本地CLI命令名或可执行文件路径(仅CLI协议使用)',
    timeout_seconds INT NOT NULL DEFAULT 120 COMMENT '单次调用超时秒数',
    max_tokens INT NULL COMMENT '默认最大输出Token数(如Anthropic接口使用)',
    enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '通道是否启用: 1启用, 0停用',
    description VARCHAR(512) NULL COMMENT '通道说明与配置指引',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_ai_provider_config_key UNIQUE (config_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI调用通道配置表';

CREATE TABLE IF NOT EXISTS ai_model_instance (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    instance_key VARCHAR(64) NOT NULL COMMENT '模型调用实例唯一标识',
    name VARCHAR(128) NOT NULL COMMENT '实例显示名称',
    provider_config_id BIGINT NOT NULL COMMENT '关联通道配置ID(ai_provider_config.id)',
    model_id VARCHAR(128) NOT NULL COMMENT '目标模型标识(传给对应通道的模型名)',
    is_default TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否为系统默认调用实例: 1是, 0否',
    enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '实例是否启用: 1启用, 0停用',
    description VARCHAR(512) NULL COMMENT '实例能力与可用性说明',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_ai_model_instance_key UNIQUE (instance_key),
    CONSTRAINT fk_ai_instance_provider FOREIGN KEY (provider_config_id) REFERENCES ai_provider_config (id) ON DELETE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI可用模型调用实例表';

CREATE TABLE IF NOT EXISTS requirement (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    req_code VARCHAR(32) NOT NULL COMMENT '易读需求编号(如 REQ-20261205-001)',
    title VARCHAR(200) NOT NULL COMMENT '一句话需求标题',
    raw_description TEXT NOT NULL COMMENT '用户提出的原始需求描述全文',
    clarified_spec TEXT NULL COMMENT '澄清确认后的明确实施口径',
    status VARCHAR(32) NOT NULL DEFAULT 'CAPTURED' COMMENT '状态: CAPTURED | IN_PROGRESS | COMPLETED | CANCELED',
    source VARCHAR(32) NOT NULL DEFAULT 'AI_CHAT' COMMENT '来源: AI_CHAT | WEB_UI | API',
    conversation_id VARCHAR(64) NULL COMMENT '关联会话ID',
    delivery_note VARCHAR(512) NULL COMMENT '交付摘要及Git Commit记录',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '提出时间',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后更新时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_requirement_code UNIQUE (req_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='需求管理表';

CREATE TABLE IF NOT EXISTS ai_call_log (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    request_id VARCHAR(64) NULL COMMENT '关联HTTP请求追踪ID(MDC requestId)',
    instance_key VARCHAR(64) NULL COMMENT '模型调用实例标识(按通道直调时可为空)',
    provider_type VARCHAR(32) NULL COMMENT '通道协议类型',
    model_id VARCHAR(128) NULL COMMENT '实际调用的模型标识',
    prompt LONGTEXT NOT NULL COMMENT '完整提示词全文',
    reply LONGTEXT NULL COMMENT '模型回复全文(失败时为空)',
    status VARCHAR(16) NOT NULL COMMENT '调用状态: SUCCESS | FAILED',
    error_message TEXT NULL COMMENT '失败时的错误信息',
    duration_ms BIGINT NOT NULL DEFAULT 0 COMMENT '调用耗时(毫秒)',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '调用时间',
    PRIMARY KEY (id),
    INDEX idx_ai_call_log_created_at (created_at),
    INDEX idx_ai_call_log_status (status),
    INDEX idx_ai_call_log_instance_key (instance_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI模型调用记录表';

CREATE TABLE IF NOT EXISTS concept_definition (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    concept_key VARCHAR(64) NOT NULL COMMENT '概念标识',
    name VARCHAR(128) NOT NULL COMMENT '概念名称',
    template VARCHAR(1000) NOT NULL COMMENT '定义句模板，槽位写 {elementKey}',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_concept_definition_key UNIQUE (concept_key),
    CONSTRAINT uk_concept_definition_name UNIQUE (name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='概念定义表';

CREATE TABLE IF NOT EXISTS concept_element (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    concept_id BIGINT NOT NULL COMMENT '所属概念ID(concept_definition.id)',
    sort_order INT NOT NULL COMMENT '在所属概念中的顺序，从1开始',
    element_key VARCHAR(64) NOT NULL COMMENT '要素标识',
    name VARCHAR(128) NOT NULL COMMENT '要素名称',
    kind VARCHAR(16) NOT NULL COMMENT '要素类型: DESCRIBED | LINKED',
    description VARCHAR(1000) NULL COMMENT '是什么，仅DESCRIBED',
    criterion VARCHAR(1000) NULL COMMENT '判据，仅DESCRIBED',
    termination VARCHAR(16) NULL COMMENT '终止状态，仅DESCRIBED',
    child_concept_id BIGINT NULL COMMENT '下一层概念ID(concept_definition.id)，仅LINKED',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_concept_element_key UNIQUE (concept_id, element_key),
    CONSTRAINT uk_concept_element_name UNIQUE (concept_id, name),
    CONSTRAINT uk_concept_element_sort_order UNIQUE (concept_id, sort_order),
    CONSTRAINT fk_concept_element_concept FOREIGN KEY (concept_id) REFERENCES concept_definition (id),
    CONSTRAINT fk_concept_element_child FOREIGN KEY (child_concept_id) REFERENCES concept_definition (id),
    CONSTRAINT chk_concept_element_kind CHECK (
        (kind = 'DESCRIBED'
            AND description IS NOT NULL
            AND criterion IS NOT NULL
            AND termination IS NOT NULL
            AND child_concept_id IS NULL)
        OR
        (kind = 'LINKED'
            AND child_concept_id IS NOT NULL
            AND description IS NULL
            AND criterion IS NULL
            AND termination IS NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='概念要素表';
