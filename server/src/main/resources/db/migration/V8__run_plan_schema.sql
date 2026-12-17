-- 运行底座（阶段 3.3）：执行计划快照表
-- 依据：《元逻辑》（版本见 AGENTS.md 第 5 节）五、3，七 V9；
-- 设计说明：docs/design/db-schema.md 第三节（原则 R5、R7 及“3. 执行计划：存快照”）与 docs/tests/README.md 三、7（一）第 2 条

CREATE TABLE run_plan (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    execution_id BIGINT NOT NULL COMMENT '所属执行(run_execution.id)，一对一关联',
    format_version VARCHAR(32) NOT NULL COMMENT '计划快照格式版本，当前固定为 baton-plan/1',
    plan_json LONGTEXT NOT NULL COMMENT '执行计划完整JSON快照(五、3，R5，V9；写入后永不修改)',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_plan_execution UNIQUE (execution_id),
    CONSTRAINT fk_run_plan_execution FOREIGN KEY (execution_id) REFERENCES run_execution (id),
    CONSTRAINT chk_run_plan_format CHECK (format_version = 'baton-plan/1')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='执行计划快照(五、3，R5，V9)：与执行一对一，随执行永久保留';
