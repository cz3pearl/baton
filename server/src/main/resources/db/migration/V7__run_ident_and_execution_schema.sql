-- 运行底座（阶段 3.1）：全局标识分配账本与单环节执行记录
-- 依据：《元逻辑》（版本见 AGENTS.md 第 5 节）一、1，一、3，五、2，五、12 G3，五、16，七 V9；
-- 设计说明：docs/design/db-schema.md 第三节（原则 R1、R7）与 docs/tests/README.md 三、7（一）

CREATE TABLE run_ident (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    seq BIGINT NOT NULL COMMENT '全局单调递增分配序号，从1开始',
    ident VARCHAR(32) NOT NULL COMMENT '全局唯一标识（小写字母开头、只含小写字母和数字，一、1；G3 永不删除、不复用）',
    allocated_for VARCHAR(16) NOT NULL COMMENT '分配用途: EXECUTION 执行(根实例) | INSTANCE 下层实例或列表项(4.2) | GENERAL 独立分配',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '分配时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_ident_seq UNIQUE (seq),
    CONSTRAINT uk_run_ident_ident UNIQUE (ident),
    CONSTRAINT chk_run_ident_seq CHECK (seq >= 1),
    CONSTRAINT chk_run_ident_for CHECK (allocated_for IN ('EXECUTION', 'INSTANCE', 'GENERAL'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='全局标识分配账本(R1、G3)：只增不删，跨执行与实例全局唯一不复用';

CREATE TABLE run_execution (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    ident VARCHAR(32) NOT NULL COMMENT '执行标识，直接用作根实例标识(一、3，五、2，R1)',
    stage_ident VARCHAR(64) NOT NULL COMMENT '环节标识，符合一、1标识符规则(五、2)',
    entry_version_id BIGINT NOT NULL COMMENT '入口类型已定稿版本(type_version.id，须为 FINAL；无 ON DELETE 保护 V9)',
    status VARCHAR(16) NOT NULL COMMENT '运行状态: CREATED 已创建 | PLANNED 已就绪 | RUNNING 执行中 | ENDED 已结束',
    outcome VARCHAR(16) NULL COMMENT '执行结局(五、16): COMPLETED 完成 | INCOMPLETE 未完成 | VOIDED 已作废；仅 ENDED 非空',
    upstream_execution_id BIGINT NULL COMMENT '绑定的上游环节执行(run_execution.id)；单环节为空，8.1多环节启用',
    superseded_by_id BIGINT NULL COMMENT '被哪次新执行取代(run_execution.id)；仅 outcome=VOIDED 时可填',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    ended_at DATETIME NULL COMMENT '结束时间，仅 ENDED 非空',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_execution_ident UNIQUE (ident),
    CONSTRAINT fk_run_execution_ident FOREIGN KEY (ident) REFERENCES run_ident (ident),
    CONSTRAINT fk_run_execution_entry_version FOREIGN KEY (entry_version_id) REFERENCES type_version (id),
    CONSTRAINT fk_run_execution_upstream FOREIGN KEY (upstream_execution_id) REFERENCES run_execution (id),
    CONSTRAINT fk_run_execution_superseded_by FOREIGN KEY (superseded_by_id) REFERENCES run_execution (id),
    CONSTRAINT chk_run_execution_status CHECK (
        (status IN ('CREATED', 'PLANNED', 'RUNNING') AND outcome IS NULL AND ended_at IS NULL AND superseded_by_id IS NULL)
        OR (status = 'ENDED' AND outcome IS NOT NULL AND outcome IN ('COMPLETED', 'INCOMPLETE') AND ended_at IS NOT NULL AND superseded_by_id IS NULL)
        OR (status = 'ENDED' AND outcome IS NOT NULL AND outcome = 'VOIDED' AND ended_at IS NOT NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='一次单环节执行记录(五、2，五、16，R1，R7)';
