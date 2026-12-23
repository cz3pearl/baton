-- 运行底座（阶段 4.4）：执行问题记录、候选项出处与判断依据素材位置、处理经过步骤表，及受阻字段外键补加
-- 依据：AGENTS.md 第 5 节指定的规范文件（一、3，五、11，五、16）与当前实施计划文件；
-- 设计说明：docs/design/db-schema.md 第三、四节（原则 R3、R7 及表划分）与 docs/tests/README.md 三、8（二）第 3 条

CREATE TABLE run_problem (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    execution_id BIGINT NOT NULL COMMENT '所属执行(run_execution.id)',
    problem_no INT NOT NULL COMMENT '本执行内递增问题序号，从1开始(对应标识 p1, p2...)',
    kind VARCHAR(32) NOT NULL COMMENT '问题种类(五、11 全部14种之一)',
    position_kind VARCHAR(16) NOT NULL COMMENT '位置类别(一、3，五、11): INSTANCE 填写期实例位置 | DEF 链接期定义位置',
    instance_id BIGINT NULL COMMENT 'INSTANCE 时指向的实例或已落地列表项节点(run_instance.id)',
    field_ident VARCHAR(64) NULL COMMENT 'INSTANCE 指向具体字段(含未落地列项列表字段)时的字段标识符',
    def_position_text VARCHAR(512) NULL COMMENT 'DEF 时链接问题的定义位置原文',
    found_at_kind VARCHAR(16) NOT NULL COMMENT '发现于类别(五、11): CHECK 校验定义位置 | VERIFICATION 核验或阶段规则',
    found_at_text VARCHAR(512) NOT NULL COMMENT '发现于的校验定义位置原文或核验/规则名称',
    found_check_text VARCHAR(2000) NULL COMMENT '发现于动态类型(dyn/...)校验时必记的当时校验原文(一、3)；其余为空',
    judgment_kind VARCHAR(24) NOT NULL COMMENT '判断来源(五、11): SYSTEM_EXPR 系统表达式计算 | AI_OR_MECHANICAL AI判断或机械检查',
    expr_text VARCHAR(2000) NULL COMMENT 'SYSTEM_EXPR 时的表达式原文',
    expr_result VARCHAR(24) NULL COMMENT 'SYSTEM_EXPR 时的计算结果: 不成立 | 不清楚 | 因空不成立 | 类型不相容',
    conclusion VARCHAR(128) NULL COMMENT 'AI_OR_MECHANICAL 时的判断结论',
    reason VARCHAR(2000) NULL COMMENT 'AI_OR_MECHANICAL 时的判断理由说明',
    cause_problem_id BIGINT NULL COMMENT '起因问题(run_problem.id，如由定义失败转为缺失或矛盾，五、11)',
    hand_to VARCHAR(16) NULL COMMENT '交出去向(五、11): USER 用户 | DESIGN 设计 | UPSTREAM 前一环节；未交出或自动解决为空',
    outcome VARCHAR(32) NULL COMMENT '问题结局(五、11): RESOLVED_AUTO | RESOLVED_USER | MISSING_TEMP | CONVERTED | HANDED_TO_DESIGN | EXECUTION_NOT_STARTED；未结为空',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录时间',
    resolved_at DATETIME NULL COMMENT '得出终局结局的时间，仅 outcome 非空时非空',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_problem_no UNIQUE (execution_id, problem_no),
    CONSTRAINT fk_run_problem_execution FOREIGN KEY (execution_id) REFERENCES run_execution (id),
    CONSTRAINT fk_run_problem_instance FOREIGN KEY (instance_id) REFERENCES run_instance (id),
    CONSTRAINT fk_run_problem_cause FOREIGN KEY (cause_problem_id) REFERENCES run_problem (id),
    CONSTRAINT chk_run_problem_no CHECK (problem_no >= 1),
    CONSTRAINT chk_run_problem_kind CHECK (
        kind IN (
            'MISSING', 'SOURCE_INVALID', 'UNCLEAR', 'CONTRADICTION', 'OMISSION', 'INCOMPLETE_LIST',
            'DEFINITION_FAILED', 'DUPLICATE', 'NON_CONVERGENT', 'UNASSIGNED', 'UNDER_DISPATCHED',
            'VERSION_UNAVAILABLE', 'VERSION_CONFLICT', 'INPUT_MISMATCH'
        )
    ),
    CONSTRAINT chk_run_problem_position CHECK (
        (position_kind = 'INSTANCE' AND instance_id IS NOT NULL AND def_position_text IS NULL
            AND kind NOT IN ('VERSION_UNAVAILABLE', 'VERSION_CONFLICT', 'INPUT_MISMATCH'))
        OR (position_kind = 'DEF' AND def_position_text IS NOT NULL AND instance_id IS NULL AND field_ident IS NULL
            AND kind IN ('VERSION_UNAVAILABLE', 'VERSION_CONFLICT', 'INPUT_MISMATCH'))
    ),
    CONSTRAINT chk_run_problem_found_at CHECK (
        (found_at_kind = 'CHECK' AND (
            (found_at_text LIKE 'dyn/%' AND found_check_text IS NOT NULL)
            OR (found_at_text LIKE 'def/%' AND found_check_text IS NULL)
        ))
        OR (found_at_kind = 'VERIFICATION' AND found_check_text IS NULL)
    ),
    CONSTRAINT chk_run_problem_judgment CHECK (
        (judgment_kind = 'SYSTEM_EXPR' AND expr_text IS NOT NULL AND expr_result IS NOT NULL
            AND expr_result IN ('不成立', '不清楚', '因空不成立', '类型不相容')
            AND conclusion IS NULL AND reason IS NULL)
        OR (judgment_kind = 'AI_OR_MECHANICAL' AND conclusion IS NOT NULL AND reason IS NOT NULL
            AND expr_text IS NULL AND expr_result IS NULL)
    ),
    CONSTRAINT chk_run_problem_lifecycle CHECK (
        (outcome IS NULL AND resolved_at IS NULL AND (hand_to IS NULL OR hand_to = 'USER'))
        OR (outcome IS NOT NULL AND resolved_at IS NOT NULL AND (
            (outcome IN ('RESOLVED_AUTO', 'CONVERTED') AND hand_to IS NULL)
            OR (outcome IN ('RESOLVED_USER', 'MISSING_TEMP') AND hand_to IS NOT NULL AND hand_to = 'USER')
            OR (outcome = 'HANDED_TO_DESIGN' AND hand_to IS NOT NULL AND hand_to = 'DESIGN')
            OR (outcome = 'EXECUTION_NOT_STARTED' AND hand_to IS NOT NULL AND hand_to IN ('DESIGN', 'UPSTREAM'))
        ))
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='执行问题记录(一、3，五、11，R3，R7)：只增不删，完整记录全部已解决与未解决问题';

CREATE TABLE run_problem_material (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    problem_id BIGINT NOT NULL COMMENT '所属问题(run_problem.id)',
    role VARCHAR(24) NOT NULL COMMENT '用途: CANDIDATE_SOURCE 列项候选项出处 | JUDGMENT_EVIDENCE 判断依据片段',
    seq INT NOT NULL COMMENT '同用途内的顺序，从1开始',
    material_doc_id BIGINT NOT NULL COMMENT '指向素材文档(run_material_doc.id)',
    start_pos INT NULL COMMENT '片段起始字符码点序号(>=1)；整份文档为空',
    end_pos INT NULL COMMENT '片段结束字符码点序号(>=start_pos)；整份文档为空',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_problem_material_seq UNIQUE (problem_id, role, seq),
    CONSTRAINT fk_run_problem_material_problem FOREIGN KEY (problem_id) REFERENCES run_problem (id),
    CONSTRAINT fk_run_problem_material_doc FOREIGN KEY (material_doc_id) REFERENCES run_material_doc (id),
    CONSTRAINT chk_run_problem_material_role CHECK (role IN ('CANDIDATE_SOURCE', 'JUDGMENT_EVIDENCE')),
    CONSTRAINT chk_run_problem_material_seq CHECK (seq >= 1),
    CONSTRAINT chk_run_problem_material_range CHECK (
        (start_pos IS NULL AND end_pos IS NULL)
        OR (start_pos IS NOT NULL AND end_pos IS NOT NULL AND start_pos >= 1 AND end_pos >= start_pos)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='问题记录关联的列项候选项出处与判断依据素材位置(一、3，五、11，R3)';

CREATE TABLE run_problem_step (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    problem_id BIGINT NOT NULL COMMENT '所属问题(run_problem.id)',
    step_no INT NOT NULL COMMENT '处理步骤顺序，从1开始',
    action VARCHAR(64) NOT NULL COMMENT '处理动作',
    result VARCHAR(2000) NOT NULL COMMENT '该步处理结果说明(含排查原因的结论)',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_problem_step_no UNIQUE (problem_id, step_no),
    CONSTRAINT fk_run_problem_step_problem FOREIGN KEY (problem_id) REFERENCES run_problem (id),
    CONSTRAINT chk_run_problem_step_no CHECK (step_no >= 1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='问题的处理经过步骤(五、11，R7)：只增不删';

ALTER TABLE run_field_state
    ADD CONSTRAINT fk_run_field_state_blocked_problem
    FOREIGN KEY (blocked_by_problem_id) REFERENCES run_problem (id);

ALTER TABLE run_field_value
    ADD CONSTRAINT fk_run_field_value_blocked_problem
    FOREIGN KEY (blocked_by_problem_id) REFERENCES run_problem (id);
