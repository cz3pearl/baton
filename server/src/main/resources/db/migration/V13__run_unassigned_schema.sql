-- V13: 未归属素材片段记录表（参考 AGENTS.md 第 5 节指定的规范文件 五、14，docs/design/db-schema.md 三）

CREATE TABLE run_unassigned (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    execution_id BIGINT NOT NULL COMMENT '所属执行(run_execution.id)',
    instance_id BIGINT NOT NULL COMMENT '产生该未归属片段的实例(run_instance.id)',
    seq INT NOT NULL COMMENT '在本实例未归属清单中的顺序，从1开始',
    material_doc_id BIGINT NOT NULL COMMENT '指向素材文档(run_material_doc.id)',
    start_pos INT NOT NULL COMMENT '片段起始字符码点序号(>=1)',
    end_pos INT NOT NULL COMMENT '片段结束字符码点序号(>=start_pos)',
    status VARCHAR(16) NOT NULL COMMENT '汇总状态(五、14): PENDING 待汇总 | ELIMINATED 已消去 | REPORTED 已上报',
    eliminated TINYINT NOT NULL DEFAULT 0 COMMENT '是否已在向上汇总时被上层覆盖消去: 0未消去, 1已消去',
    eliminated_by_instance_id BIGINT NULL COMMENT '消去该片段的上层实例(run_instance.id)；仅 status=ELIMINATED 非空',
    eliminated_by_field_ident VARCHAR(64) NULL COMMENT '消去该片段的上层已确认字段标识符；仅 status=ELIMINATED 非空',
    reported_problem_id BIGINT NULL COMMENT '到根实例未消去时生成的未归属问题(run_problem.id)；仅 status=REPORTED 非空',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_unassigned_inst_seq UNIQUE (instance_id, seq),
    CONSTRAINT uk_run_unassigned_problem UNIQUE (reported_problem_id),
    CONSTRAINT fk_run_unassigned_execution FOREIGN KEY (execution_id) REFERENCES run_execution (id),
    CONSTRAINT fk_run_unassigned_instance FOREIGN KEY (instance_id) REFERENCES run_instance (id),
    CONSTRAINT fk_run_unassigned_doc FOREIGN KEY (material_doc_id) REFERENCES run_material_doc (id),
    CONSTRAINT fk_run_unassigned_elim_instance FOREIGN KEY (eliminated_by_instance_id) REFERENCES run_instance (id),
    CONSTRAINT fk_run_unassigned_problem FOREIGN KEY (reported_problem_id) REFERENCES run_problem (id),
    CONSTRAINT chk_run_unassigned_seq CHECK (seq >= 1),
    CONSTRAINT chk_run_unassigned_range CHECK (start_pos >= 1 AND end_pos >= start_pos),
    CONSTRAINT chk_run_unassigned_status CHECK (
        (status = 'PENDING' AND eliminated = 0
            AND eliminated_by_instance_id IS NULL AND eliminated_by_field_ident IS NULL AND reported_problem_id IS NULL)
        OR (status = 'ELIMINATED' AND eliminated = 1
            AND eliminated_by_instance_id IS NOT NULL AND eliminated_by_field_ident IS NOT NULL AND reported_problem_id IS NULL)
        OR (status = 'REPORTED' AND eliminated = 0
            AND eliminated_by_instance_id IS NULL AND eliminated_by_field_ident IS NULL AND reported_problem_id IS NOT NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='还原检查发现的未归属素材片段及逐层向上汇总消去记录(一、3，五、14，R1，R3，R7)';
