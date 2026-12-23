-- 运行底座（阶段 4.1）：执行素材文档表
-- 依据：AGENTS.md 第 5 节指定的规范文件（一、3，五、3，五、13，五、15）与当前实施计划文件；
-- 设计说明：docs/design/db-schema.md 第三节（原则 R4、R7 及 run_material_doc 表划分）与 docs/tests/README.md 三、8（二）第 1 条

CREATE TABLE run_material_doc (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    execution_id BIGINT NOT NULL COMMENT '所属执行(run_execution.id)',
    doc_no INT NOT NULL COMMENT '执行内递增文档序号，从1开始，对应素材位置 src/dN 中的 N(一、3)',
    source_kind VARCHAR(16) NOT NULL COMMENT '文档来源: RAW_DATA 原始数据 | USER_SUPPLEMENT 用户补充',
    content LONGTEXT NOT NULL COMMENT '文档原文全文(R4 登记后永不修改)',
    char_count INT NOT NULL COMMENT '按Unicode码点计的字符总数(>=1，供 src/dN/起~止 边界校验)',
    replaces_doc_id BIGINT NULL COMMENT '原始数据变更时所替换的本执行旧文档(run_material_doc.id，仅 RAW_DATA 可填，R4)',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '登记时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_material_doc_no UNIQUE (execution_id, doc_no),
    CONSTRAINT uk_run_material_doc_replaces UNIQUE (replaces_doc_id),
    CONSTRAINT fk_run_material_doc_execution FOREIGN KEY (execution_id) REFERENCES run_execution (id),
    CONSTRAINT fk_run_material_doc_replaces FOREIGN KEY (replaces_doc_id) REFERENCES run_material_doc (id),
    CONSTRAINT chk_run_material_doc_no CHECK (doc_no >= 1),
    CONSTRAINT chk_run_material_doc_char_count CHECK (char_count >= 1),
    CONSTRAINT chk_run_material_doc_source CHECK (
        (source_kind = 'RAW_DATA')
        OR (source_kind = 'USER_SUPPLEMENT' AND replaces_doc_id IS NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='执行素材文档(一、3，R4，R7)：按进入顺序编号 src/dN，登记后永不修改或删除';
