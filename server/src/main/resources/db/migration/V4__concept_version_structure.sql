-- 1. 新建概念版本表 concept_version（版本保存后不可修改，无 updated_at）
CREATE TABLE concept_version (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    concept_id BIGINT NOT NULL COMMENT '所属概念ID(concept_definition.id)',
    version_no INT NOT NULL COMMENT '版本号，从1开始',
    template VARCHAR(1000) NOT NULL COMMENT '定义句模板，槽位写 {elementKey}',
    change_note VARCHAR(1000) NULL COMMENT '变更说明，可空(v1为空)',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '保存时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_concept_version_no UNIQUE (concept_id, version_no),
    CONSTRAINT fk_concept_version_concept FOREIGN KEY (concept_id) REFERENCES concept_definition (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='概念版本表';

-- 2. 将现有概念定义迁移为各自的 v1 版本（v1 的 change_note 为空，保留原保存时间与模板）
INSERT INTO concept_version (concept_id, version_no, template, change_note, created_at)
SELECT id, 1, template, NULL, created_at
FROM concept_definition
ORDER BY id ASC;

-- 3. 暂存并转换现有要素（归属到各自概念的 v1，并将 child_concept_id 映射为对应下层概念 v1 的 version_id）
CREATE TABLE concept_element_v4_tmp (
    old_id BIGINT NOT NULL,
    version_id BIGINT NOT NULL,
    sort_order INT NOT NULL,
    element_key VARCHAR(64) NOT NULL,
    name VARCHAR(128) NOT NULL,
    kind VARCHAR(16) NOT NULL,
    description VARCHAR(1000) NULL,
    criterion VARCHAR(1000) NULL,
    termination VARCHAR(16) NULL,
    child_version_id BIGINT NULL,
    created_at DATETIME NOT NULL,
    updated_at DATETIME NOT NULL,
    PRIMARY KEY (old_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO concept_element_v4_tmp (
    old_id, version_id, sort_order, element_key, name, kind,
    description, criterion, termination, child_version_id, created_at, updated_at
)
SELECT
    e.id,
    v.id,
    e.sort_order,
    e.element_key,
    e.name,
    e.kind,
    e.description,
    e.criterion,
    e.termination,
    cv.id,
    e.created_at,
    e.updated_at
FROM concept_element e
INNER JOIN concept_version v
    ON v.concept_id = e.concept_id AND v.version_no = 1
LEFT JOIN concept_version cv
    ON cv.concept_id = e.child_concept_id AND cv.version_no = 1
ORDER BY e.id ASC;

-- 4. 重建版本化的 concept_element 表并无损迁回全部要素数据
DROP TABLE concept_element;

CREATE TABLE concept_element (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    version_id BIGINT NOT NULL COMMENT '所属概念版本ID(concept_version.id)',
    sort_order INT NOT NULL COMMENT '在所属版本中的顺序，从1开始',
    element_key VARCHAR(64) NOT NULL COMMENT '要素标识',
    name VARCHAR(128) NOT NULL COMMENT '要素名称',
    kind VARCHAR(16) NOT NULL COMMENT '要素类型: DESCRIBED | LINKED',
    description VARCHAR(1000) NULL COMMENT '是什么，仅DESCRIBED',
    criterion VARCHAR(1000) NULL COMMENT '判据，仅DESCRIBED',
    termination VARCHAR(16) NULL COMMENT '终止状态: LEAF | SPLIT | DEFERRED | UNDECIDED，仅DESCRIBED',
    child_version_id BIGINT NULL COMMENT '下一层概念版本ID(concept_version.id)，仅LINKED',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_concept_element_key UNIQUE (version_id, element_key),
    CONSTRAINT uk_concept_element_name UNIQUE (version_id, name),
    CONSTRAINT uk_concept_element_sort_order UNIQUE (version_id, sort_order),
    INDEX idx_concept_element_child_version (child_version_id),
    CONSTRAINT fk_concept_element_version FOREIGN KEY (version_id) REFERENCES concept_version (id),
    CONSTRAINT fk_concept_element_child_version FOREIGN KEY (child_version_id) REFERENCES concept_version (id),
    CONSTRAINT chk_concept_element_termination CHECK (
        termination IS NULL OR termination IN ('LEAF', 'SPLIT', 'DEFERRED', 'UNDECIDED')
    ),
    CONSTRAINT chk_concept_element_kind CHECK (
        (kind = 'DESCRIBED'
            AND description IS NOT NULL
            AND criterion IS NOT NULL
            AND termination IS NOT NULL
            AND termination IN ('LEAF', 'SPLIT', 'DEFERRED', 'UNDECIDED')
            AND child_version_id IS NULL)
        OR
        (kind = 'LINKED'
            AND child_version_id IS NOT NULL
            AND description IS NULL
            AND criterion IS NULL
            AND termination IS NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='概念要素表';

INSERT INTO concept_element (
    version_id, sort_order, element_key, name, kind,
    description, criterion, termination, child_version_id, created_at, updated_at
)
SELECT
    version_id, sort_order, element_key, name, kind,
    description, criterion, termination, child_version_id, created_at, updated_at
FROM concept_element_v4_tmp
ORDER BY old_id ASC;

DROP TABLE concept_element_v4_tmp;

-- 5. 从 concept_definition 移除已迁入版本表的 template 列
ALTER TABLE concept_definition DROP COLUMN template;
