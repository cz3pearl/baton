-- V14: 人工引导回答注解记录表与影响范围依据素材片段表（参考 AGENTS.md 第 5 节指定的规范文件 五、13，docs/design/db-schema.md 三）

ALTER TABLE run_material_doc
    ADD CONSTRAINT uk_run_material_doc_id_exec UNIQUE (id, execution_id);

ALTER TABLE run_instance
    ADD CONSTRAINT uk_run_instance_id_exec UNIQUE (id, execution_id);

ALTER TABLE run_problem
    ADD CONSTRAINT uk_run_problem_id_exec UNIQUE (id, execution_id);

CREATE TABLE run_annotation (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    execution_id BIGINT NOT NULL COMMENT '所属执行(run_execution.id)',
    annotation_no INT NOT NULL COMMENT '本执行内单调递增注解序号，从1开始(对应标识 a1, a2...)',
    asking_instance_id BIGINT NOT NULL COMMENT '提问当时的复合实例(run_instance.id，即使后续重建作废仍保留追溯链)',
    asking_field_ident VARCHAR(128) NOT NULL COMMENT '当次提问的字段标识符',
    problem_id BIGINT NOT NULL COMMENT '所针对的待引导问题(run_problem.id)',
    material_doc_id BIGINT NOT NULL COMMENT '登记的用户补充素材文档(run_material_doc.id)',
    question_text TEXT NOT NULL COMMENT '当次向用户提的问题原文',
    impact_status VARCHAR(24) NOT NULL COMMENT '影响范围判定状态: DEFAULT_LOCAL 6.2默认本实例 | NO_PROPAGATE 6.3判定不传递 | PROPAGATED 6.3判定向上传递',
    target_instance_id BIGINT NULL COMMENT 'PROPAGATED 时的传递终点严格上层祖先实例(run_instance.id)；其余为空',
    impact_reason TEXT NULL COMMENT 'NO_PROPAGATE 或 PROPAGATED 时影响范围判定的理由说明；DEFAULT_LOCAL 为空',
    regen_start_instance_id BIGINT NULL COMMENT '触发重新生成时被作废的原起点复合实例(run_instance.id)；仅判定不重建时为空',
    new_start_instance_id BIGINT NULL COMMENT '触发重新生成时新建的同槽位起点复合实例(run_instance.id)；仅判定不重建时为空',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_annotation_id_exec UNIQUE (id, execution_id),
    CONSTRAINT uk_run_annotation_exec_no UNIQUE (execution_id, annotation_no),
    CONSTRAINT uk_run_annotation_exec_doc UNIQUE (execution_id, material_doc_id),
    CONSTRAINT fk_run_annotation_execution FOREIGN KEY (execution_id) REFERENCES run_execution (id),
    CONSTRAINT fk_run_annotation_asking_inst FOREIGN KEY (asking_instance_id, execution_id) REFERENCES run_instance (id, execution_id),
    CONSTRAINT fk_run_annotation_problem FOREIGN KEY (problem_id, execution_id) REFERENCES run_problem (id, execution_id),
    CONSTRAINT fk_run_annotation_doc FOREIGN KEY (material_doc_id, execution_id) REFERENCES run_material_doc (id, execution_id),
    CONSTRAINT fk_run_annotation_target_inst FOREIGN KEY (target_instance_id, execution_id) REFERENCES run_instance (id, execution_id),
    CONSTRAINT fk_run_annotation_regen_start FOREIGN KEY (regen_start_instance_id, execution_id) REFERENCES run_instance (id, execution_id),
    CONSTRAINT fk_run_annotation_new_start FOREIGN KEY (new_start_instance_id, execution_id) REFERENCES run_instance (id, execution_id),
    CONSTRAINT chk_run_annotation_no CHECK (annotation_no >= 1),
    CONSTRAINT chk_run_annotation_impact CHECK (
        (impact_status = 'DEFAULT_LOCAL' AND target_instance_id IS NULL AND impact_reason IS NULL)
        OR (impact_status = 'NO_PROPAGATE' AND target_instance_id IS NULL AND impact_reason IS NOT NULL)
        OR (impact_status = 'PROPAGATED' AND target_instance_id IS NOT NULL AND impact_reason IS NOT NULL
            AND target_instance_id <> asking_instance_id)
    ),
    CONSTRAINT chk_run_annotation_regen_pair CHECK (
        (regen_start_instance_id IS NULL AND new_start_instance_id IS NULL)
        OR (regen_start_instance_id IS NOT NULL AND new_start_instance_id IS NOT NULL
            AND regen_start_instance_id <> new_start_instance_id)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='人工引导回答注解记录(五、13，R3，R7)：只增不删，关联提问实例、问题、补充文档与影响范围终点';

CREATE TABLE run_annotation_evidence (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    annotation_id BIGINT NOT NULL COMMENT '所属人工注解(run_annotation.id)',
    execution_id BIGINT NOT NULL COMMENT '所属执行(run_execution.id)',
    seq INT NOT NULL COMMENT '上浮依据片段顺序，从1开始',
    material_doc_id BIGINT NOT NULL COMMENT '依据所在的用户补充素材文档(run_material_doc.id)',
    start_pos INT NOT NULL COMMENT '片段起始字符码点序号(>=1，含端点，一、3)',
    end_pos INT NOT NULL COMMENT '片段结束字符码点序号(>=start_pos，含端点，一、3)',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_annotation_ev_seq UNIQUE (annotation_id, seq),
    CONSTRAINT fk_run_annotation_ev_ann FOREIGN KEY (annotation_id, execution_id) REFERENCES run_annotation (id, execution_id),
    CONSTRAINT fk_run_annotation_ev_doc FOREIGN KEY (material_doc_id, execution_id) REFERENCES run_material_doc (id, execution_id),
    CONSTRAINT chk_run_annotation_ev_seq CHECK (seq >= 1),
    CONSTRAINT chk_run_annotation_ev_range CHECK (start_pos >= 1 AND end_pos >= start_pos)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='影响范围判定向上传递的依据素材片段(一、3，五、13，R3，R7)';
