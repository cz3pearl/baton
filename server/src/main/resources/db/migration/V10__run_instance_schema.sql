-- 运行底座（阶段 4.2）：运行期实例、实例素材、字段状态与提取结果表
-- 依据：AGENTS.md 第 5 节指定的规范文件（一、3，五、2，五、15，五、16，G1–G4）与当前实施计划文件；
-- 设计说明：docs/design/db-schema.md 第三、四节（原则 R1–R3、R6、R7 及表划分）与 docs/tests/README.md 三、8（二）第 2 条

CREATE TABLE run_instance (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    ident VARCHAR(32) NOT NULL COMMENT '全局唯一实例或列表项标识(一、1，一、3，R1，G3)',
    execution_id BIGINT NOT NULL COMMENT '所属执行(run_execution.id)',
    parent_instance_id BIGINT NULL COMMENT '上层实例(run_instance.id)；根实例为空(R3)',
    parent_field_ident VARCHAR(64) NULL COMMENT '挂在上层实例的哪个字段下；根实例为空(R3)',
    item_seq INT NULL COMMENT '作为列表项时在列表中的顺序，从1开始；根实例及非列表子实例为空',
    node_kind VARCHAR(24) NOT NULL COMMENT '节点类别: COMPOSITE 复合或定义数据实例 | LIST_ITEM_LEAF 值或引用列表项节点(R1)',
    type_kind VARCHAR(24) NULL COMMENT 'COMPOSITE 时的类型来源: STATIC_OR_BUILTIN(type_version.id) | DYNAMIC(7.1 run_dynamic_type.id)；LIST_ITEM_LEAF 为空',
    type_version_id BIGINT NULL COMMENT 'STATIC_OR_BUILTIN 时指向的类型版本(type_version.id，含定稿静态类型及R6内置定义复合类型)',
    dynamic_type_id BIGINT NULL COMMENT 'DYNAMIC 时指向的动态类型(7.1 建 run_dynamic_type 后加外键)',
    status VARCHAR(16) NOT NULL COMMENT '处理状态: PROCESSING 处理中 | COMPLETED 已完成(G4 处理完不再改)',
    voided TINYINT NOT NULL DEFAULT 0 COMMENT '是否已作废(五、15，R2): 0未作废, 1已作废',
    active_marker TINYINT NULL COMMENT '未作废为1，已作废为空；配合唯一键约束同一列表槽位至多一个活跃项',
    void_reason VARCHAR(255) NULL COMMENT '作废原因；仅 voided=1 非空',
    voided_by_instance_id BIGINT NULL COMMENT '引起本次作废的新生成起点实例(run_instance.id)；仅 voided=1 可填',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    completed_at DATETIME NULL COMMENT '处理完成时间，仅 status=COMPLETED 非空',
    voided_at DATETIME NULL COMMENT '作废时间，仅 voided=1 非空',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_instance_ident UNIQUE (ident),
    CONSTRAINT uk_run_instance_active_list_item UNIQUE (parent_instance_id, parent_field_ident, item_seq, active_marker),
    CONSTRAINT fk_run_instance_ident FOREIGN KEY (ident) REFERENCES run_ident (ident),
    CONSTRAINT fk_run_instance_execution FOREIGN KEY (execution_id) REFERENCES run_execution (id),
    CONSTRAINT fk_run_instance_parent FOREIGN KEY (parent_instance_id) REFERENCES run_instance (id),
    CONSTRAINT fk_run_instance_type_version FOREIGN KEY (type_version_id) REFERENCES type_version (id),
    CONSTRAINT fk_run_instance_voided_by FOREIGN KEY (voided_by_instance_id) REFERENCES run_instance (id),
    CONSTRAINT chk_run_instance_parent CHECK (
        (parent_instance_id IS NULL AND parent_field_ident IS NULL AND item_seq IS NULL AND node_kind = 'COMPOSITE')
        OR (parent_instance_id IS NOT NULL AND parent_field_ident IS NOT NULL AND (item_seq IS NULL OR item_seq >= 1))
    ),
    CONSTRAINT chk_run_instance_node_type CHECK (
        (node_kind = 'COMPOSITE' AND type_kind IS NOT NULL AND (
            (type_kind = 'STATIC_OR_BUILTIN' AND type_version_id IS NOT NULL AND dynamic_type_id IS NULL)
            OR (type_kind = 'DYNAMIC' AND type_version_id IS NULL AND dynamic_type_id IS NOT NULL)
        ))
        OR (node_kind = 'LIST_ITEM_LEAF' AND parent_instance_id IS NOT NULL AND item_seq IS NOT NULL AND item_seq >= 1
            AND type_kind IS NULL AND type_version_id IS NULL AND dynamic_type_id IS NULL)
    ),
    CONSTRAINT chk_run_instance_status CHECK (
        (status = 'PROCESSING' AND completed_at IS NULL)
        OR (status = 'COMPLETED' AND completed_at IS NOT NULL)
    ),
    CONSTRAINT chk_run_instance_voided CHECK (
        (voided = 0 AND active_marker IS NOT NULL AND active_marker = 1
            AND void_reason IS NULL AND voided_by_instance_id IS NULL AND voided_at IS NULL)
        OR (voided = 1 AND active_marker IS NULL
            AND void_reason IS NOT NULL AND voided_at IS NOT NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='运行期实例与列表项节点(一、3，五、2，五、15，R1–R3，R6，G3，G4)';

CREATE TABLE run_instance_material (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    instance_id BIGINT NOT NULL COMMENT '所属复合实例(run_instance.id)',
    seq INT NOT NULL COMMENT '在本实例素材列表中的顺序，从1开始',
    material_doc_id BIGINT NOT NULL COMMENT '指向素材文档(run_material_doc.id)',
    start_pos INT NULL COMMENT '起始字符码点序号(>=1)；整份文档时为空',
    end_pos INT NULL COMMENT '结束字符码点序号(>=start_pos)；整份文档时为空',
    source_kind VARCHAR(24) NOT NULL COMMENT '并入来源(五、2): INHERITED 上层传下(根实例为初始原始数据) | LOOKBACK 回查并入 | USER_SUPPLEMENT 用户补充',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_instance_material_seq UNIQUE (instance_id, seq),
    CONSTRAINT fk_run_instance_material_instance FOREIGN KEY (instance_id) REFERENCES run_instance (id),
    CONSTRAINT fk_run_instance_material_doc FOREIGN KEY (material_doc_id) REFERENCES run_material_doc (id),
    CONSTRAINT chk_run_instance_material_seq CHECK (seq >= 1),
    CONSTRAINT chk_run_instance_material_range CHECK (
        (start_pos IS NULL AND end_pos IS NULL)
        OR (start_pos IS NOT NULL AND end_pos IS NOT NULL AND start_pos >= 1 AND end_pos >= start_pos)
    ),
    CONSTRAINT chk_run_instance_material_source CHECK (
        source_kind IN ('INHERITED', 'LOOKBACK', 'USER_SUPPLEMENT')
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='实例关联的素材位置列表(一、3，五、2，R3)';

CREATE TABLE run_field_state (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    instance_id BIGINT NOT NULL COMMENT '所属复合实例(run_instance.id)',
    field_seq INT NOT NULL COMMENT '字段在所属类型定义中的S4处理顺序，从1开始',
    field_ident VARCHAR(64) NOT NULL COMMENT '字段标识符',
    status VARCHAR(24) NOT NULL COMMENT '字段状态(五、2，五、16): PENDING 待处理 | CONFIRMED 已确认 | AWAITING_GUIDE 待引导 | BLOCKED 受阻 | MISSING_TEMP 暂缺',
    blocked_by_problem_id BIGINT NULL COMMENT 'status=BLOCKED 时受阻于哪条交给设计的问题(4.4 建 run_problem 后加外键)',
    missing_provided_by VARCHAR(255) NULL COMMENT 'status=MISSING_TEMP 时由谁提供(五、16)',
    missing_provide_when VARCHAR(255) NULL COMMENT 'status=MISSING_TEMP 时何时提供(五、16)',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间(仅实例完成前或未结问题流转时可变，G4)',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_field_state_seq UNIQUE (instance_id, field_seq),
    CONSTRAINT uk_run_field_state_ident UNIQUE (instance_id, field_ident),
    CONSTRAINT fk_run_field_state_instance FOREIGN KEY (instance_id) REFERENCES run_instance (id),
    CONSTRAINT chk_run_field_state_seq CHECK (field_seq >= 1),
    CONSTRAINT chk_run_field_state_status CHECK (
        (status IN ('PENDING', 'CONFIRMED', 'AWAITING_GUIDE')
            AND blocked_by_problem_id IS NULL AND missing_provided_by IS NULL AND missing_provide_when IS NULL)
        OR (status = 'BLOCKED'
            AND blocked_by_problem_id IS NOT NULL AND missing_provided_by IS NULL AND missing_provide_when IS NULL)
        OR (status = 'MISSING_TEMP'
            AND blocked_by_problem_id IS NULL AND missing_provided_by IS NOT NULL AND missing_provide_when IS NOT NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='实例字段级整体状态(五、2，五、16，G1，G4)：承接空可选字段、0项列表及受阻/待引导/暂缺';

CREATE TABLE run_field_value (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    field_state_id BIGINT NOT NULL COMMENT '所属实例字段(run_field_state.id)',
    item_seq INT NOT NULL COMMENT '提取结果序号，从1开始；非列表字段固定为1，列表字段为已落地项序号1..k',
    list_item_instance_id BIGINT NULL COMMENT '列表字段每项对应的全局唯一节点(run_instance.id)；非列表字段为空(R1)',
    value_kind VARCHAR(16) NOT NULL COMMENT '值的种类(五、2): LITERAL 字面量 | COMPOSITE 下层实例 | REF 引用 | DEF_DATA 类型定义数据(R6)',
    literal_value VARCHAR(4000) NULL COMMENT 'LITERAL 时的规范写法文本',
    child_instance_id BIGINT NULL COMMENT 'COMPOSITE 或 DEF_DATA 时指向的下层复合/定义数据实例(run_instance.id)',
    ref_instance_id BIGINT NULL COMMENT 'REF 时指向的被引用列表项节点(run_instance.id，R3)',
    source_kind VARCHAR(24) NOT NULL COMMENT '出处种类(五、2): ORIGINAL 原文 | LOOKBACK 原文(回查) | INFERENCE 推断 | DEFINITION 定义 | USER_SUPPLEMENT 用户补充',
    item_status VARCHAR(24) NOT NULL COMMENT '本条提取结果状态(五、2): PENDING 待处理 | CONFIRMED 已确认 | AWAITING_GUIDE 待引导 | BLOCKED 受阻 | MISSING_TEMP 暂缺',
    blocked_by_problem_id BIGINT NULL COMMENT 'item_status=BLOCKED 时关联的问题(4.4 建 run_problem 后加外键)',
    missing_provided_by VARCHAR(255) NULL COMMENT 'item_status=MISSING_TEMP 时由谁提供',
    missing_provide_when VARCHAR(255) NULL COMMENT 'item_status=MISSING_TEMP 时何时提供',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_field_value_seq UNIQUE (field_state_id, item_seq),
    CONSTRAINT uk_run_field_value_list_item UNIQUE (list_item_instance_id),
    CONSTRAINT uk_run_field_value_child UNIQUE (child_instance_id),
    CONSTRAINT fk_run_field_value_field_state FOREIGN KEY (field_state_id) REFERENCES run_field_state (id),
    CONSTRAINT fk_run_field_value_list_item FOREIGN KEY (list_item_instance_id) REFERENCES run_instance (id),
    CONSTRAINT fk_run_field_value_child FOREIGN KEY (child_instance_id) REFERENCES run_instance (id),
    CONSTRAINT fk_run_field_value_ref FOREIGN KEY (ref_instance_id) REFERENCES run_instance (id),
    CONSTRAINT chk_run_field_value_seq CHECK (item_seq >= 1),
    CONSTRAINT chk_run_field_value_payload CHECK (
        (value_kind = 'LITERAL' AND literal_value IS NOT NULL AND child_instance_id IS NULL AND ref_instance_id IS NULL)
        OR (value_kind = 'COMPOSITE' AND child_instance_id IS NOT NULL AND literal_value IS NULL AND ref_instance_id IS NULL
            AND (list_item_instance_id IS NULL OR list_item_instance_id = child_instance_id))
        OR (value_kind = 'REF' AND ref_instance_id IS NOT NULL AND literal_value IS NULL AND child_instance_id IS NULL
            AND source_kind <> 'DEFINITION'
            AND (list_item_instance_id IS NULL OR list_item_instance_id <> ref_instance_id))
        OR (value_kind = 'DEF_DATA' AND child_instance_id IS NOT NULL AND list_item_instance_id IS NULL
            AND literal_value IS NULL AND ref_instance_id IS NULL
            AND source_kind = 'DEFINITION')
    ),
    CONSTRAINT chk_run_field_value_source CHECK (
        source_kind IN ('ORIGINAL', 'LOOKBACK', 'INFERENCE', 'DEFINITION', 'USER_SUPPLEMENT')
    ),
    CONSTRAINT chk_run_field_value_status CHECK (
        (item_status IN ('PENDING', 'CONFIRMED', 'AWAITING_GUIDE')
            AND blocked_by_problem_id IS NULL AND missing_provided_by IS NULL AND missing_provide_when IS NULL)
        OR (item_status = 'BLOCKED'
            AND blocked_by_problem_id IS NOT NULL AND missing_provided_by IS NULL AND missing_provide_when IS NULL)
        OR (item_status = 'MISSING_TEMP'
            AND blocked_by_problem_id IS NULL AND missing_provided_by IS NOT NULL AND missing_provide_when IS NOT NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='字段提取结果(五、2，R1–R3，R6)：每行一个值、出处与状态';

CREATE TABLE run_value_source (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    field_value_id BIGINT NOT NULL COMMENT '所属字段提取结果(run_field_value.id)',
    seq INT NOT NULL COMMENT '出处或依据条目顺序，从1开始',
    entry_kind VARCHAR(24) NOT NULL COMMENT '条目类别: MATERIAL 素材位置 | BASIS_POSITION 推断依据实例位置(一、3，R3)',
    material_doc_id BIGINT NULL COMMENT 'MATERIAL 时指向的素材文档(run_material_doc.id)',
    start_pos INT NULL COMMENT 'MATERIAL 片段起始字符码点序号(>=1)；整份文档为空',
    end_pos INT NULL COMMENT 'MATERIAL 片段结束字符码点序号(>=start_pos)；整份文档为空',
    basis_instance_id BIGINT NULL COMMENT 'BASIS_POSITION 时指向的依据实例或列表项节点(run_instance.id)',
    basis_field_ident VARCHAR(64) NULL COMMENT 'BASIS_POSITION 指向字段时的字段标识符；指向实例或列表项本身时为空',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_value_source_seq UNIQUE (field_value_id, seq),
    CONSTRAINT fk_run_value_source_field_value FOREIGN KEY (field_value_id) REFERENCES run_field_value (id),
    CONSTRAINT fk_run_value_source_doc FOREIGN KEY (material_doc_id) REFERENCES run_material_doc (id),
    CONSTRAINT fk_run_value_source_basis_instance FOREIGN KEY (basis_instance_id) REFERENCES run_instance (id),
    CONSTRAINT chk_run_value_source_seq CHECK (seq >= 1),
    CONSTRAINT chk_run_value_source_entry CHECK (
        (entry_kind = 'MATERIAL' AND material_doc_id IS NOT NULL
            AND basis_instance_id IS NULL AND basis_field_ident IS NULL
            AND ((start_pos IS NULL AND end_pos IS NULL)
                OR (start_pos IS NOT NULL AND end_pos IS NOT NULL AND start_pos >= 1 AND end_pos >= start_pos)))
        OR (entry_kind = 'BASIS_POSITION' AND basis_instance_id IS NOT NULL
            AND material_doc_id IS NULL AND start_pos IS NULL AND end_pos IS NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='字段提取结果的出处位置与推断依据(一、3，五、2，R3)';
