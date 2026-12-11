-- 类型库（定义）表结构
-- 依据：《元逻辑》（版本见 AGENTS.md 第 5 节）二、5，三，七，附录 A；交换格式 docs/design/exchange-format.md
-- 设计说明：docs/design/db-schema.md
-- 计划第 2.1 步把本文件作为新的 Flyway 迁移；旧的 concept_* 表不动。
--
-- 约定：
-- 1. 对象之间一律用外键引用；外键不设级联动作，删除草稿时由程序按“从下到上”的顺序逐表删除。
-- 2. 取值码与交换格式的对应：数量 REQUIRED=必填 OPTIONAL=可选 LIST=列表；
--    作用对象 SELF=本身 EACH=每项 WHOLE=整体；写法 NATURAL=自然语言 EXPRESSION=表达式 BUILTIN=内置。
-- 3. 类型引用统一用四列表示：type_ref_kind、type_version_ref_id、type_def_ref_id、type_path。
--    VERSION：指向一个版本行（内置类型，或已定稿的静态类型）；
--    DRAFT：指向一个类型（同一设计内的草稿，不带版本）；
--    DYNAMIC：动态类型，type_path 记 {} 里的路径，如 value_form、indicator.value_form。
-- 4. 已定稿的版本不可修改、不可删除（V1、V9），由程序保证并有测试覆盖。

CREATE TABLE type_design (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    name VARCHAR(128) NOT NULL COMMENT '设计名称',
    description VARCHAR(1000) NULL COMMENT '设计说明',
    status VARCHAR(16) NOT NULL COMMENT '状态: OPEN 进行中 | FINALIZED 已定稿 | ABANDONED 已放弃',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    finalized_at DATETIME NULL COMMENT '定稿时间，仅 FINALIZED',
    PRIMARY KEY (id),
    CONSTRAINT uk_type_design_name UNIQUE (name),
    CONSTRAINT chk_type_design_status CHECK (
        (status = 'FINALIZED' AND finalized_at IS NOT NULL)
        OR (status IN ('OPEN', 'ABANDONED') AND finalized_at IS NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='设计：一组一起设计、一起定稿的草稿';

CREATE TABLE type_def (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    full_name VARCHAR(255) NOT NULL COMMENT '类型全名，不带版本，如 def/goal/effect、def/core/text',
    kind VARCHAR(16) NOT NULL COMMENT '种类: BUILTIN 内置 | STATIC 静态',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_type_def_full_name UNIQUE (full_name),
    CONSTRAINT chk_type_def_kind CHECK (
        (kind = 'BUILTIN' AND full_name LIKE 'def/core/%')
        OR (kind = 'STATIC' AND full_name LIKE 'def/%' AND full_name NOT LIKE 'def/core/%')
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='类型：按全名一行，各个版本和草稿在 type_version';

CREATE TABLE type_version (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    type_id BIGINT NOT NULL COMMENT '所属类型(type_def.id)',
    status VARCHAR(16) NOT NULL COMMENT '状态: BUILTIN 内置 | DRAFT 草稿 | FINAL 已定稿',
    version_no INT NULL COMMENT '版本号，从1开始；仅 FINAL',
    unversioned_marker TINYINT NULL COMMENT '不带版本号的行（草稿、内置）为1，已定稿为空；与 type_id 唯一，保证一个类型同一时间最多一份草稿',
    category VARCHAR(16) NOT NULL COMMENT '类别: VALUE 值类型（只有内置） | COMPOSITE 复合类型',
    design_id BIGINT NULL COMMENT '所属设计(type_design.id)：草稿必填；定稿版本记定稿时所在的设计，级联升级产生的版本可以为空；内置为空',
    package_seq INT NULL COMMENT '在设计或内置包中的顺序，从1开始；导出时按此顺序；草稿、内置必填，定稿时沿用',
    name VARCHAR(128) NOT NULL COMMENT '名称（给人看的类型名）',
    description VARCHAR(2000) NULL COMMENT '类型的描述',
    sentence VARCHAR(2000) NULL COMMENT '定义句原文；复合类型必填',
    language_version VARCHAR(16) NOT NULL COMMENT '依据的规范版本，如 9.3',
    change_note VARCHAR(1000) NULL COMMENT '变更说明',
    upgrade_reason VARCHAR(16) NULL COMMENT '升级原因(V7): SELF 自身修改 | CASCADE 级联；FINAL 必填，级联生成的 DRAFT 预记 CASCADE',
    deprecated TINYINT NOT NULL DEFAULT 0 COMMENT '是否标为不再推荐(V9)；仅 FINAL 可为1',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间（只有草稿会变）',
    finalized_at DATETIME NULL COMMENT '定稿时间，仅 FINAL',
    PRIMARY KEY (id),
    CONSTRAINT uk_type_version_no UNIQUE (type_id, version_no),
    CONSTRAINT uk_type_version_unversioned UNIQUE (type_id, unversioned_marker),
    CONSTRAINT uk_type_version_package_seq UNIQUE (design_id, package_seq),
    CONSTRAINT fk_type_version_type FOREIGN KEY (type_id) REFERENCES type_def (id),
    CONSTRAINT fk_type_version_design FOREIGN KEY (design_id) REFERENCES type_design (id),
    CONSTRAINT chk_type_version_status CHECK (
        (status = 'FINAL' AND version_no IS NOT NULL AND version_no >= 1 AND unversioned_marker IS NULL
            AND finalized_at IS NOT NULL AND upgrade_reason IS NOT NULL)
        OR (status = 'DRAFT' AND version_no IS NULL AND unversioned_marker = 1
            AND finalized_at IS NULL AND (upgrade_reason IS NULL OR upgrade_reason = 'CASCADE') AND deprecated = 0
            AND design_id IS NOT NULL AND package_seq IS NOT NULL)
        OR (status = 'BUILTIN' AND version_no IS NULL AND unversioned_marker = 1
            AND finalized_at IS NULL AND upgrade_reason IS NULL AND deprecated = 0
            AND design_id IS NULL AND package_seq IS NOT NULL)
    ),
    CONSTRAINT chk_type_version_upgrade CHECK (
        upgrade_reason IS NULL OR upgrade_reason IN ('SELF', 'CASCADE')
    ),
    CONSTRAINT chk_type_version_category CHECK (
        (category = 'VALUE' AND status = 'BUILTIN' AND sentence IS NULL)
        OR (category = 'COMPOSITE' AND sentence IS NOT NULL)
    ),
    CONSTRAINT chk_type_version_seq CHECK (package_seq IS NULL OR package_seq >= 1),
    CONSTRAINT chk_type_version_deprecated CHECK (deprecated IN (0, 1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='类型的一个版本、一份草稿，或一个内置类型';

CREATE TABLE type_version_cause (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    version_id BIGINT NOT NULL COMMENT '升级产生的版本或级联草稿(type_version.id)',
    seq INT NOT NULL COMMENT '原因顺序，从1开始',
    cause_version_id BIGINT NOT NULL COMMENT '引起本次升级的下层版本(type_version.id)',
    PRIMARY KEY (id),
    CONSTRAINT uk_type_version_cause_seq UNIQUE (version_id, seq),
    CONSTRAINT uk_type_version_cause_target UNIQUE (version_id, cause_version_id),
    CONSTRAINT fk_type_version_cause_version FOREIGN KEY (version_id) REFERENCES type_version (id),
    CONSTRAINT fk_type_version_cause_target FOREIGN KEY (cause_version_id) REFERENCES type_version (id),
    CONSTRAINT chk_type_version_cause_seq CHECK (seq >= 1),
    CONSTRAINT chk_type_version_cause_not_self CHECK (version_id <> cause_version_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='版本升级的原因版本(V7)：级联升级换上的全部下层新版本';

CREATE TABLE type_param (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    version_id BIGINT NOT NULL COMMENT '所属版本(type_version.id)',
    seq INT NOT NULL COMMENT '在参数中的顺序，从1开始',
    identifier VARCHAR(64) NOT NULL COMMENT '参数标识符，不带$',
    name VARCHAR(128) NOT NULL COMMENT '参数名称',
    quantity VARCHAR(16) NOT NULL COMMENT '数量: REQUIRED 必填 | OPTIONAL 可选 | LIST 列表',
    type_ref_kind VARCHAR(16) NOT NULL COMMENT '类型引用: VERSION | DRAFT（参数不能是动态类型）',
    type_version_ref_id BIGINT NULL COMMENT 'VERSION 时指向的版本(type_version.id)',
    type_def_ref_id BIGINT NULL COMMENT 'DRAFT 时指向的类型(type_def.id)',
    PRIMARY KEY (id),
    CONSTRAINT uk_type_param_seq UNIQUE (version_id, seq),
    CONSTRAINT uk_type_param_identifier UNIQUE (version_id, identifier),
    CONSTRAINT uk_type_param_name UNIQUE (version_id, name),
    CONSTRAINT fk_type_param_version FOREIGN KEY (version_id) REFERENCES type_version (id),
    CONSTRAINT fk_type_param_type_version FOREIGN KEY (type_version_ref_id) REFERENCES type_version (id),
    CONSTRAINT fk_type_param_type_def FOREIGN KEY (type_def_ref_id) REFERENCES type_def (id),
    CONSTRAINT chk_type_param_seq CHECK (seq >= 1),
    CONSTRAINT chk_type_param_quantity CHECK (quantity IN ('REQUIRED', 'OPTIONAL', 'LIST')),
    CONSTRAINT chk_type_param_type_ref CHECK (
        (type_ref_kind = 'VERSION' AND type_version_ref_id IS NOT NULL AND type_def_ref_id IS NULL)
        OR (type_ref_kind = 'DRAFT' AND type_def_ref_id IS NOT NULL AND type_version_ref_id IS NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='依据参数';

CREATE TABLE type_field (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    version_id BIGINT NOT NULL COMMENT '所属版本(type_version.id)',
    seq INT NOT NULL COMMENT '在字段中的顺序，从1开始；也是处理顺序(S4)',
    identifier VARCHAR(64) NOT NULL COMMENT '字段标识符',
    name VARCHAR(128) NOT NULL COMMENT '字段名称',
    quantity VARCHAR(16) NOT NULL COMMENT '数量: REQUIRED 必填 | OPTIONAL 可选 | LIST 列表',
    min_items INT NULL COMMENT '至少几项，仅列表且必填',
    max_items INT NULL COMMENT '最多几项，仅列表，可空',
    value_mode VARCHAR(16) NOT NULL COMMENT '取值方式: TYPE 自己存值 | REF 引用列表中的一项',
    type_ref_kind VARCHAR(16) NULL COMMENT '类型引用: VERSION | DRAFT | DYNAMIC；仅 TYPE',
    type_version_ref_id BIGINT NULL COMMENT 'VERSION 时指向的版本(type_version.id)',
    type_def_ref_id BIGINT NULL COMMENT 'DRAFT 时指向的类型(type_def.id)',
    type_path VARCHAR(255) NULL COMMENT 'DYNAMIC 时 {} 里的路径，如 value_form、indicator.value_form',
    ref_field_id BIGINT NULL COMMENT 'REF 时被引用的列表字段(type_field.id)，同一版本内的字段；定稿时须排在前面，由 S9 检查',
    ref_param_id BIGINT NULL COMMENT 'REF 时被引用的列表参数(type_param.id)，同一版本',
    description VARCHAR(2000) NULL COMMENT '字段描述',
    PRIMARY KEY (id),
    CONSTRAINT uk_type_field_seq UNIQUE (version_id, seq),
    CONSTRAINT uk_type_field_identifier UNIQUE (version_id, identifier),
    CONSTRAINT uk_type_field_name UNIQUE (version_id, name),
    CONSTRAINT fk_type_field_version FOREIGN KEY (version_id) REFERENCES type_version (id),
    CONSTRAINT fk_type_field_type_version FOREIGN KEY (type_version_ref_id) REFERENCES type_version (id),
    CONSTRAINT fk_type_field_type_def FOREIGN KEY (type_def_ref_id) REFERENCES type_def (id),
    CONSTRAINT fk_type_field_ref_field FOREIGN KEY (ref_field_id) REFERENCES type_field (id),
    CONSTRAINT fk_type_field_ref_param FOREIGN KEY (ref_param_id) REFERENCES type_param (id),
    CONSTRAINT chk_type_field_seq CHECK (seq >= 1),
    CONSTRAINT chk_type_field_quantity CHECK (
        (quantity = 'LIST' AND min_items IS NOT NULL AND min_items >= 0
            AND (max_items IS NULL OR (max_items >= min_items AND max_items >= 1)))
        OR (quantity IN ('REQUIRED', 'OPTIONAL') AND min_items IS NULL AND max_items IS NULL)
    ),
    CONSTRAINT chk_type_field_value_mode CHECK (
        (value_mode = 'TYPE' AND ref_field_id IS NULL AND ref_param_id IS NULL AND (
            (type_ref_kind = 'VERSION' AND type_version_ref_id IS NOT NULL AND type_def_ref_id IS NULL AND type_path IS NULL)
            OR (type_ref_kind = 'DRAFT' AND type_def_ref_id IS NOT NULL AND type_version_ref_id IS NULL AND type_path IS NULL)
            OR (type_ref_kind = 'DYNAMIC' AND type_path IS NOT NULL AND type_version_ref_id IS NULL AND type_def_ref_id IS NULL)
        ))
        OR (value_mode = 'REF' AND type_ref_kind IS NULL AND type_version_ref_id IS NULL
            AND type_def_ref_id IS NULL AND type_path IS NULL AND (
            (ref_field_id IS NOT NULL AND ref_param_id IS NULL)
            OR (ref_field_id IS NULL AND ref_param_id IS NOT NULL)
        ))
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='字段';

CREATE TABLE type_field_arg (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    field_id BIGINT NOT NULL COMMENT '所属字段(type_field.id)',
    seq INT NOT NULL COMMENT '在传参中的顺序，从1开始',
    param_identifier VARCHAR(64) NOT NULL COMMENT '给下层类型的哪个参数传值，不带$',
    value_text VARCHAR(1000) NOT NULL COMMENT '传入的值，按“值”的句法存原文',
    PRIMARY KEY (id),
    CONSTRAINT uk_type_field_arg_seq UNIQUE (field_id, seq),
    CONSTRAINT uk_type_field_arg_param UNIQUE (field_id, param_identifier),
    CONSTRAINT fk_type_field_arg_field FOREIGN KEY (field_id) REFERENCES type_field (id),
    CONSTRAINT chk_type_field_arg_seq CHECK (seq >= 1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='传参';

CREATE TABLE type_check (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    version_id BIGINT NOT NULL COMMENT '所属版本(type_version.id)',
    seq INT NOT NULL COMMENT '序号，从1开始，即定义位置中“类型校验n”的 n',
    form VARCHAR(16) NOT NULL COMMENT '写法: NATURAL 自然语言 | EXPRESSION 表达式 | BUILTIN 内置（只用于内置类型）',
    content VARCHAR(2000) NOT NULL COMMENT '校验原文；内置校验为代码名',
    PRIMARY KEY (id),
    CONSTRAINT uk_type_check_seq UNIQUE (version_id, seq),
    CONSTRAINT fk_type_check_version FOREIGN KEY (version_id) REFERENCES type_version (id),
    CONSTRAINT chk_type_check_seq CHECK (seq >= 1),
    CONSTRAINT chk_type_check_form CHECK (form IN ('NATURAL', 'EXPRESSION', 'BUILTIN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='类型校验；作用对象一律为“本身”，不另存';

CREATE TABLE type_field_check (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    field_id BIGINT NOT NULL COMMENT '所属字段(type_field.id)',
    seq INT NOT NULL COMMENT '序号，从1开始，即定义位置中“字段校验n”的 n',
    scope VARCHAR(16) NOT NULL COMMENT '作用对象: SELF 本身 | EACH 每项 | WHOLE 整体',
    form VARCHAR(16) NOT NULL COMMENT '写法: NATURAL 自然语言 | EXPRESSION 表达式 | BUILTIN 内置（只用于内置类型）',
    content VARCHAR(2000) NOT NULL COMMENT '校验原文，简写已展开；内置校验为代码名',
    PRIMARY KEY (id),
    CONSTRAINT uk_type_field_check_seq UNIQUE (field_id, seq),
    CONSTRAINT fk_type_field_check_field FOREIGN KEY (field_id) REFERENCES type_field (id),
    CONSTRAINT chk_type_field_check_seq CHECK (seq >= 1),
    CONSTRAINT chk_type_field_check_scope CHECK (scope IN ('SELF', 'EACH', 'WHOLE')),
    CONSTRAINT chk_type_field_check_form CHECK (form IN ('NATURAL', 'EXPRESSION', 'BUILTIN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='字段校验';

CREATE TABLE type_literal_ref (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    check_id BIGINT NULL COMMENT '出现在哪条类型校验(type_check.id)',
    field_check_id BIGINT NULL COMMENT '出现在哪条字段校验(type_field_check.id)',
    arg_id BIGINT NULL COMMENT '出现在哪个传参(type_field_arg.id)',
    literal_text VARCHAR(255) NOT NULL COMMENT '原文中的写法，如 def/core/boolean、def/goal/effect@3',
    ref_kind VARCHAR(16) NOT NULL COMMENT '类型引用: VERSION | DRAFT',
    type_version_ref_id BIGINT NULL COMMENT 'VERSION 时指向的版本(type_version.id)',
    type_def_ref_id BIGINT NULL COMMENT 'DRAFT 时指向的类型(type_def.id)',
    PRIMARY KEY (id),
    CONSTRAINT fk_type_literal_ref_check FOREIGN KEY (check_id) REFERENCES type_check (id),
    CONSTRAINT fk_type_literal_ref_field_check FOREIGN KEY (field_check_id) REFERENCES type_field_check (id),
    CONSTRAINT fk_type_literal_ref_arg FOREIGN KEY (arg_id) REFERENCES type_field_arg (id),
    CONSTRAINT fk_type_literal_ref_type_version FOREIGN KEY (type_version_ref_id) REFERENCES type_version (id),
    CONSTRAINT fk_type_literal_ref_type_def FOREIGN KEY (type_def_ref_id) REFERENCES type_def (id),
    CONSTRAINT chk_type_literal_ref_owner CHECK (
        (check_id IS NOT NULL AND field_check_id IS NULL AND arg_id IS NULL)
        OR (check_id IS NULL AND field_check_id IS NOT NULL AND arg_id IS NULL)
        OR (check_id IS NULL AND field_check_id IS NULL AND arg_id IS NOT NULL)
    ),
    CONSTRAINT chk_type_literal_ref_kind CHECK (
        (ref_kind = 'VERSION' AND type_version_ref_id IS NOT NULL AND type_def_ref_id IS NULL)
        OR (ref_kind = 'DRAFT' AND type_def_ref_id IS NOT NULL AND type_version_ref_id IS NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='校验和传参原文中出现的类型字面量(V2)；保存时从原文提取，供外键约束和依赖查询';
