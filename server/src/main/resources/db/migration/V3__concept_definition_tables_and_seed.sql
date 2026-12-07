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

-- 初始化概念定义拆解内容（幂等插入，先插概念再插要素）
INSERT IGNORE INTO concept_definition
    (concept_key, name, template)
VALUES
    ('goal', '目标', '{beneficiary}在某{scenario}下产生某种{effect}；在{restriction}和{resource}之内，通过某个{solution}实现，并且能{verdict}是否达成。'),
    ('effect', '作用', '从{current_state}到{expected_state}的可观察变化。');

INSERT IGNORE INTO concept_element
    (concept_id, sort_order, element_key, name, kind, description, criterion, termination, child_concept_id)
SELECT c.id, 1, 'beneficiary', '受益者', 'DESCRIBED',
       '作用落在其身上的角色', '能指出具体是哪个角色', 'LEAF', NULL
FROM concept_definition c WHERE c.concept_key = 'goal';

INSERT IGNORE INTO concept_element
    (concept_id, sort_order, element_key, name, kind, description, criterion, termination, child_concept_id)
SELECT c.id, 2, 'scenario', '场景', 'DESCRIBED',
       '作用发生的情境：在什么情况下、做什么事', '能重现', 'SPLIT', NULL
FROM concept_definition c WHERE c.concept_key = 'goal';

INSERT IGNORE INTO concept_element
    (concept_id, sort_order, element_key, name, kind, description, criterion, termination, child_concept_id)
SELECT c.id, 3, 'effect', '作用', 'LINKED',
       NULL, NULL, NULL,
       (SELECT child.id FROM concept_definition child WHERE child.concept_key = 'effect')
FROM concept_definition c WHERE c.concept_key = 'goal';

INSERT IGNORE INTO concept_element
    (concept_id, sort_order, element_key, name, kind, description, criterion, termination, child_concept_id)
SELECT c.id, 4, 'restriction', '限制', 'DESCRIBED',
       '达成过程中不能违反的条件', '每一条都能判断有没有被违反', 'LEAF', NULL
FROM concept_definition c WHERE c.concept_key = 'goal';

INSERT IGNORE INTO concept_element
    (concept_id, sort_order, element_key, name, kind, description, criterion, termination, child_concept_id)
SELECT c.id, 5, 'resource', '资源', 'DESCRIBED',
       '达成目标可以动用的东西', '还要获取的写明从哪里来', 'LEAF', NULL
FROM concept_definition c WHERE c.concept_key = 'goal';

INSERT IGNORE INTO concept_element
    (concept_id, sort_order, element_key, name, kind, description, criterion, termination, child_concept_id)
SELECT c.id, 6, 'solution', '方案', 'DESCRIBED',
       '实现作用的做法', '挂在它服务的作用下面', 'DEFERRED', NULL
FROM concept_definition c WHERE c.concept_key = 'goal';

INSERT IGNORE INTO concept_element
    (concept_id, sort_order, element_key, name, kind, description, criterion, termination, child_concept_id)
SELECT c.id, 7, 'verdict', '判定', 'DESCRIBED',
       '判断某条作用有没有发生的标准', '拿到结果能回答是或否；需要时间才显现的，写明观察时点', 'UNDECIDED', NULL
FROM concept_definition c WHERE c.concept_key = 'goal';

INSERT IGNORE INTO concept_element
    (concept_id, sort_order, element_key, name, kind, description, criterion, termination, child_concept_id)
SELECT c.id, 1, 'current_state', '现状', 'DESCRIBED',
       '变化的起点', '只写事实，不带评价词', 'UNDECIDED', NULL
FROM concept_definition c WHERE c.concept_key = 'effect';

INSERT IGNORE INTO concept_element
    (concept_id, sort_order, element_key, name, kind, description, criterion, termination, child_concept_id)
SELECT c.id, 2, 'expected_state', '期望', 'DESCRIBED',
       '变化的终点', '能度量，衡量方式与现状一致', 'UNDECIDED', NULL
FROM concept_definition c WHERE c.concept_key = 'effect';
