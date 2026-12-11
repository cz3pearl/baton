-- 内置类型（def/core/*）种子数据
-- 由 me.mzj.baton.lang.db.BuiltinSeedSqlGenerator 从 docs/design/types/builtin.json 机械生成，请勿手工修改。

-- type_def
INSERT INTO type_def (full_name, kind) VALUES ('def/core/text', 'BUILTIN');
INSERT INTO type_def (full_name, kind) VALUES ('def/core/time_point', 'BUILTIN');
INSERT INTO type_def (full_name, kind) VALUES ('def/core/time_span', 'BUILTIN');
INSERT INTO type_def (full_name, kind) VALUES ('def/core/relative_time', 'BUILTIN');
INSERT INTO type_def (full_name, kind) VALUES ('def/core/number', 'BUILTIN');
INSERT INTO type_def (full_name, kind) VALUES ('def/core/boolean', 'BUILTIN');
INSERT INTO type_def (full_name, kind) VALUES ('def/core/type_ref', 'BUILTIN');
INSERT INTO type_def (full_name, kind) VALUES ('def/core/value_type_def', 'BUILTIN');
INSERT INTO type_def (full_name, kind) VALUES ('def/core/composite_type_def', 'BUILTIN');
INSERT INTO type_def (full_name, kind) VALUES ('def/core/field', 'BUILTIN');
INSERT INTO type_def (full_name, kind) VALUES ('def/core/list_spec', 'BUILTIN');
INSERT INTO type_def (full_name, kind) VALUES ('def/core/param', 'BUILTIN');
INSERT INTO type_def (full_name, kind) VALUES ('def/core/argument', 'BUILTIN');
INSERT INTO type_def (full_name, kind) VALUES ('def/core/check', 'BUILTIN');

-- type_version
INSERT INTO type_version (type_id, status, version_no, unversioned_marker, category, design_id, package_seq, name, description, sentence, language_version, change_note, upgrade_reason, deprecated, finalized_at)
VALUES (
    (SELECT id FROM type_def WHERE full_name = 'def/core/text'),
    'BUILTIN', NULL, 1, 'VALUE', NULL, 1,
    '文本', '无序，不可枚举',
    NULL,
    '9.10', NULL, NULL, 0, NULL
);
INSERT INTO type_version (type_id, status, version_no, unversioned_marker, category, design_id, package_seq, name, description, sentence, language_version, change_note, upgrade_reason, deprecated, finalized_at)
VALUES (
    (SELECT id FROM type_def WHERE full_name = 'def/core/time_point'),
    'BUILTIN', NULL, 1, 'VALUE', NULL, 2,
    '时点', '有序（比较方式见第一部分第 5 节）',
    NULL,
    '9.10', NULL, NULL, 0, NULL
);
INSERT INTO type_version (type_id, status, version_no, unversioned_marker, category, design_id, package_seq, name, description, sentence, language_version, change_note, upgrade_reason, deprecated, finalized_at)
VALUES (
    (SELECT id FROM type_def WHERE full_name = 'def/core/time_span'),
    'BUILTIN', NULL, 1, 'VALUE', NULL, 3,
    '时间段', '没有先后，只用在“属于”的右边',
    NULL,
    '9.10', NULL, NULL, 0, NULL
);
INSERT INTO type_version (type_id, status, version_no, unversioned_marker, category, design_id, package_seq, name, description, sentence, language_version, change_note, upgrade_reason, deprecated, finalized_at)
VALUES (
    (SELECT id FROM type_def WHERE full_name = 'def/core/relative_time'),
    'BUILTIN', NULL, 1, 'VALUE', NULL, 4,
    '相对时间', '只有同一事件的相对时间之间有先后',
    NULL,
    '9.10', NULL, NULL, 0, NULL
);
INSERT INTO type_version (type_id, status, version_no, unversioned_marker, category, design_id, package_seq, name, description, sentence, language_version, change_note, upgrade_reason, deprecated, finalized_at)
VALUES (
    (SELECT id FROM type_def WHERE full_name = 'def/core/number'),
    'BUILTIN', NULL, 1, 'VALUE', NULL, 5,
    '数值', '有序',
    NULL,
    '9.10', NULL, NULL, 0, NULL
);
INSERT INTO type_version (type_id, status, version_no, unversioned_marker, category, design_id, package_seq, name, description, sentence, language_version, change_note, upgrade_reason, deprecated, finalized_at)
VALUES (
    (SELECT id FROM type_def WHERE full_name = 'def/core/boolean'),
    'BUILTIN', NULL, 1, 'VALUE', NULL, 6,
    '布尔', '是 / 否；可枚举',
    NULL,
    '9.10', NULL, NULL, 0, NULL
);
INSERT INTO type_version (type_id, status, version_no, unversioned_marker, category, design_id, package_seq, name, description, sentence, language_version, change_note, upgrade_reason, deprecated, finalized_at)
VALUES (
    (SELECT id FROM type_def WHERE full_name = 'def/core/type_ref'),
    'BUILTIN', NULL, 1, 'VALUE', NULL, 7,
    '类型', '值是一个类型：类型字面量，或者看得到的某个动态类型。只用在内置定义格式里，记录“某处用的是哪个类型”，如字段的类型、值类型的基础；自定义类型不能声明这种字段或参数（S19）。表达式里可以通过定义数据间接取到它的值，如 {期望.基础}，用于比较两个类型是否相同',
    NULL,
    '9.10', NULL, NULL, 0, NULL
);
INSERT INTO type_version (type_id, status, version_no, unversioned_marker, category, design_id, package_seq, name, description, sentence, language_version, change_note, upgrade_reason, deprecated, finalized_at)
VALUES (
    (SELECT id FROM type_def WHERE full_name = 'def/core/value_type_def'),
    'BUILTIN', NULL, 1, 'COMPOSITE', NULL, 8,
    '值类型定义', NULL,
    '[名为“{readable_name}”的值类型 | 未命名的值类型]，[说明：{description} | 无说明]：以{base}为基础，[可选值为{options} | 不限定可选值]，可选值有序：{options_ordered}，[不低于{min_value} | 无下限]，[不高于{max_value} | 无上限]。',
    '9.10', NULL, NULL, 0, NULL
);
INSERT INTO type_version (type_id, status, version_no, unversioned_marker, category, design_id, package_seq, name, description, sentence, language_version, change_note, upgrade_reason, deprecated, finalized_at)
VALUES (
    (SELECT id FROM type_def WHERE full_name = 'def/core/composite_type_def'),
    'BUILTIN', NULL, 1, 'COMPOSITE', NULL, 9,
    '复合类型定义', NULL,
    '{name}（{readable_name}），[说明：{description} | 无说明]，[参数为{params} | 无参数]，字段为{fields}，[类型校验为{type_checks} | 无类型校验]；定义句为“{sentence}”。',
    '9.10', NULL, NULL, 0, NULL
);
INSERT INTO type_version (type_id, status, version_no, unversioned_marker, category, design_id, package_seq, name, description, sentence, language_version, change_note, upgrade_reason, deprecated, finalized_at)
VALUES (
    (SELECT id FROM type_def WHERE full_name = 'def/core/field'),
    'BUILTIN', NULL, 1, 'COMPOSITE', NULL, 10,
    '字段', NULL,
    '{name}（{identifier}）：{quantity}，[{list_spec} | 非列表]，[类型为{type} | 不单独写类型]，[引用{ref_target}中的一项 | 不是引用]，[传参{arguments} | 无传参]，[{description} | 无描述]，[字段校验为{field_checks} | 无字段校验]。',
    '9.10', NULL, NULL, 0, NULL
);
INSERT INTO type_version (type_id, status, version_no, unversioned_marker, category, design_id, package_seq, name, description, sentence, language_version, change_note, upgrade_reason, deprecated, finalized_at)
VALUES (
    (SELECT id FROM type_def WHERE full_name = 'def/core/list_spec'),
    'BUILTIN', NULL, 1, 'COMPOSITE', NULL, 11,
    '列表规格', NULL,
    '至少{min_items}项，[最多{max_items}项 | 不限最多项数]。',
    '9.10', NULL, NULL, 0, NULL
);
INSERT INTO type_version (type_id, status, version_no, unversioned_marker, category, design_id, package_seq, name, description, sentence, language_version, change_note, upgrade_reason, deprecated, finalized_at)
VALUES (
    (SELECT id FROM type_def WHERE full_name = 'def/core/param'),
    'BUILTIN', NULL, 1, 'COMPOSITE', NULL, 12,
    '参数', NULL,
    '参数{name}（{identifier}）：{quantity}，类型为{type}。',
    '9.10', NULL, NULL, 0, NULL
);
INSERT INTO type_version (type_id, status, version_no, unversioned_marker, category, design_id, package_seq, name, description, sentence, language_version, change_note, upgrade_reason, deprecated, finalized_at)
VALUES (
    (SELECT id FROM type_def WHERE full_name = 'def/core/argument'),
    'BUILTIN', NULL, 1, 'COMPOSITE', NULL, 13,
    '传参', NULL,
    '{param} = {value}',
    '9.10', NULL, NULL, 0, NULL
);
INSERT INTO type_version (type_id, status, version_no, unversioned_marker, category, design_id, package_seq, name, description, sentence, language_version, change_note, upgrade_reason, deprecated, finalized_at)
VALUES (
    (SELECT id FROM type_def WHERE full_name = 'def/core/check'),
    'BUILTIN', NULL, 1, 'COMPOSITE', NULL, 14,
    '校验', NULL,
    '（{scope}，{form}）{content}',
    '9.10', NULL, NULL, 0, NULL
);

-- children of def/core/value_type_def (BUILTIN)
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/value_type_def' AND v.status = 'BUILTIN'),
    1, 'readable_name', '可读名', 'OPTIONAL', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '用于显示，不要求唯一'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/value_type_def' AND v.status = 'BUILTIN'),
    2, 'description', '描述', 'OPTIONAL', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '这个值类型的含义；基础是数值时，写明口径（单位、统计方式等）'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/value_type_def' AND v.status = 'BUILTIN'),
    3, 'base', '基础', 'REQUIRED', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/type_ref' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '以哪个值类型为基础'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/value_type_def' AND v.status = 'BUILTIN'),
    4, 'options', '可选值', 'LIST', 0, NULL, 'TYPE', 'DYNAMIC',
    NULL, NULL, 'base',
    NULL, NULL,
    '允许取的值；为空表示不限定'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/value_type_def' AND v.status = 'BUILTIN'),
    5, 'options_ordered', '可选值有序', 'REQUIRED', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/boolean' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '可选值的先后是否表示高低'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/value_type_def' AND v.status = 'BUILTIN'),
    6, 'min_value', '最小值', 'OPTIONAL', NULL, NULL, 'TYPE', 'DYNAMIC',
    NULL, NULL, 'base',
    NULL, NULL,
    '允许的最小值'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/value_type_def' AND v.status = 'BUILTIN'),
    7, 'max_value', '最大值', 'OPTIONAL', NULL, NULL, 'TYPE', 'DYNAMIC',
    NULL, NULL, 'base',
    NULL, NULL,
    '允许的最大值'
);
INSERT INTO type_field_check (field_id, seq, scope, form, content)
VALUES (
    (SELECT f.id FROM type_field f JOIN type_version v ON v.id = f.version_id JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/value_type_def' AND v.status = 'BUILTIN' AND f.identifier = 'base'),
    1, 'SELF', 'BUILTIN', 'base_is_value_type'
);
INSERT INTO type_check (version_id, seq, form, content)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/value_type_def' AND v.status = 'BUILTIN'),
    1, 'EXPRESSION', '{min_value} 为空 或 {max_value} 为空 或 {min_value} 不高于 {max_value}'
);
INSERT INTO type_check (version_id, seq, form, content)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/value_type_def' AND v.status = 'BUILTIN'),
    2, 'EXPRESSION', '{options_ordered} 等于 否 或 {options} 不为空'
);
INSERT INTO type_check (version_id, seq, form, content)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/value_type_def' AND v.status = 'BUILTIN'),
    3, 'BUILTIN', 'bounds_need_ordered_base'
);
INSERT INTO type_check (version_id, seq, form, content)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/value_type_def' AND v.status = 'BUILTIN'),
    4, 'BUILTIN', 'ordered_base_keeps_order'
);

-- children of def/core/composite_type_def (BUILTIN)
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/composite_type_def' AND v.status = 'BUILTIN'),
    1, 'readable_name', '可读名', 'REQUIRED', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '由 AI 给出，用于显示和提升，不要求唯一'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/composite_type_def' AND v.status = 'BUILTIN'),
    2, 'name', '名称', 'REQUIRED', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '给人看的类型名'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/composite_type_def' AND v.status = 'BUILTIN'),
    3, 'description', '描述', 'OPTIONAL', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '这个类型覆盖什么'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/composite_type_def' AND v.status = 'BUILTIN'),
    4, 'params', '参数', 'LIST', 0, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/param' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    NULL
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/composite_type_def' AND v.status = 'BUILTIN'),
    5, 'sentence', '定义句', 'REQUIRED', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '把各字段串成一句话的模板'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/composite_type_def' AND v.status = 'BUILTIN'),
    6, 'fields', '字段', 'LIST', 1, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/field' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    NULL
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/composite_type_def' AND v.status = 'BUILTIN'),
    7, 'type_checks', '类型校验', 'LIST', 0, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/check' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    NULL
);
INSERT INTO type_check (version_id, seq, form, content)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/composite_type_def' AND v.status = 'BUILTIN'),
    1, 'BUILTIN', 'static_rules'
);
INSERT INTO type_check (version_id, seq, form, content)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/composite_type_def' AND v.status = 'BUILTIN'),
    2, 'BUILTIN', 'type_check_scope_self'
);

-- children of def/core/field (BUILTIN)
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/field' AND v.status = 'BUILTIN'),
    1, 'identifier', '标识符', 'REQUIRED', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '字段的标识符，在所属类型内唯一'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/field' AND v.status = 'BUILTIN'),
    2, 'name', '名称', 'REQUIRED', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '给人看的字段名'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/field' AND v.status = 'BUILTIN'),
    3, 'quantity', '数量', 'REQUIRED', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '必填、可选或列表'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/field' AND v.status = 'BUILTIN'),
    4, 'list_spec', '列表规格', 'OPTIONAL', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/list_spec' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    NULL
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/field' AND v.status = 'BUILTIN'),
    5, 'type', '类型', 'OPTIONAL', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/type_ref' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '字段的类型（取值方式为自己存值时）'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/field' AND v.status = 'BUILTIN'),
    6, 'ref_target', '引用目标', 'OPTIONAL', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '引用哪个列表的项（取值方式为引用时），写成名字：排在前面的列表字段写它的标识符，列表参数写 $参数标识符'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/field' AND v.status = 'BUILTIN'),
    7, 'arguments', '传参', 'LIST', 0, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/argument' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    NULL
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/field' AND v.status = 'BUILTIN'),
    8, 'description', '描述', 'OPTIONAL', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '说明这个字段要提取什么'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/field' AND v.status = 'BUILTIN'),
    9, 'field_checks', '字段校验', 'LIST', 0, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/check' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    NULL
);
INSERT INTO type_field_check (field_id, seq, scope, form, content)
VALUES (
    (SELECT f.id FROM type_field f JOIN type_version v ON v.id = f.version_id JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/field' AND v.status = 'BUILTIN' AND f.identifier = 'identifier'),
    1, 'SELF', 'BUILTIN', 'identifier_syntax'
);
INSERT INTO type_field_check (field_id, seq, scope, form, content)
VALUES (
    (SELECT f.id FROM type_field f JOIN type_version v ON v.id = f.version_id JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/field' AND v.status = 'BUILTIN' AND f.identifier = 'quantity'),
    1, 'SELF', 'EXPRESSION', '{quantity} 属于 {"必填", "可选", "列表"}'
);
INSERT INTO type_field_check (field_id, seq, scope, form, content)
VALUES (
    (SELECT f.id FROM type_field f JOIN type_version v ON v.id = f.version_id JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/field' AND v.status = 'BUILTIN' AND f.identifier = 'ref_target'),
    1, 'SELF', 'BUILTIN', 'ref_target_syntax'
);
INSERT INTO type_field_check (field_id, seq, scope, form, content)
VALUES (
    (SELECT f.id FROM type_field f JOIN type_version v ON v.id = f.version_id JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/field' AND v.status = 'BUILTIN' AND f.identifier = 'field_checks'),
    1, 'EACH', 'EXPRESSION', '({quantity} 等于 "列表" 且 {field_checks.scope} 不等于 "本身") 或 ({quantity} 不等于 "列表" 且 {field_checks.scope} 等于 "本身")'
);
INSERT INTO type_check (version_id, seq, form, content)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/field' AND v.status = 'BUILTIN'),
    1, 'EXPRESSION', '({quantity} 等于 "列表" 且 {list_spec} 不为空) 或 ({quantity} 不等于 "列表" 且 {list_spec} 为空)'
);
INSERT INTO type_check (version_id, seq, form, content)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/field' AND v.status = 'BUILTIN'),
    2, 'EXPRESSION', '({type} 不为空 且 {ref_target} 为空) 或 ({type} 为空 且 {ref_target} 不为空)'
);
INSERT INTO type_check (version_id, seq, form, content)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/field' AND v.status = 'BUILTIN'),
    3, 'BUILTIN', 'description_required'
);

-- children of def/core/list_spec (BUILTIN)
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/list_spec' AND v.status = 'BUILTIN'),
    1, 'min_items', '至少几项', 'REQUIRED', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/number' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '列表至少要有几项'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/list_spec' AND v.status = 'BUILTIN'),
    2, 'max_items', '最多几项', 'OPTIONAL', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/number' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '列表最多能有几项'
);
INSERT INTO type_field_check (field_id, seq, scope, form, content)
VALUES (
    (SELECT f.id FROM type_field f JOIN type_version v ON v.id = f.version_id JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/list_spec' AND v.status = 'BUILTIN' AND f.identifier = 'min_items'),
    1, 'SELF', 'BUILTIN', 'non_negative_integer'
);
INSERT INTO type_field_check (field_id, seq, scope, form, content)
VALUES (
    (SELECT f.id FROM type_field f JOIN type_version v ON v.id = f.version_id JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/list_spec' AND v.status = 'BUILTIN' AND f.identifier = 'max_items'),
    1, 'SELF', 'BUILTIN', 'non_negative_integer'
);
INSERT INTO type_check (version_id, seq, form, content)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/list_spec' AND v.status = 'BUILTIN'),
    1, 'EXPRESSION', '{max_items} 为空 或 ({min_items} 不高于 {max_items} 且 {max_items} 不低于 1)'
);

-- children of def/core/param (BUILTIN)
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/param' AND v.status = 'BUILTIN'),
    1, 'identifier', '标识符', 'REQUIRED', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '参数的标识符，在所属类型内唯一'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/param' AND v.status = 'BUILTIN'),
    2, 'name', '名称', 'REQUIRED', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '给人看的参数名'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/param' AND v.status = 'BUILTIN'),
    3, 'quantity', '数量', 'REQUIRED', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '必填、可选或列表'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/param' AND v.status = 'BUILTIN'),
    4, 'type', '类型', 'REQUIRED', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/type_ref' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '参数的类型；列表参数写元素的类型'
);
INSERT INTO type_field_check (field_id, seq, scope, form, content)
VALUES (
    (SELECT f.id FROM type_field f JOIN type_version v ON v.id = f.version_id JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/param' AND v.status = 'BUILTIN' AND f.identifier = 'identifier'),
    1, 'SELF', 'BUILTIN', 'identifier_syntax'
);
INSERT INTO type_field_check (field_id, seq, scope, form, content)
VALUES (
    (SELECT f.id FROM type_field f JOIN type_version v ON v.id = f.version_id JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/param' AND v.status = 'BUILTIN' AND f.identifier = 'quantity'),
    1, 'SELF', 'EXPRESSION', '{quantity} 属于 {"必填", "可选", "列表"}'
);
INSERT INTO type_field_check (field_id, seq, scope, form, content)
VALUES (
    (SELECT f.id FROM type_field f JOIN type_version v ON v.id = f.version_id JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/param' AND v.status = 'BUILTIN' AND f.identifier = 'type'),
    1, 'SELF', 'BUILTIN', 'param_type_static'
);

-- children of def/core/argument (BUILTIN)
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/argument' AND v.status = 'BUILTIN'),
    1, 'param', '参数标识符', 'REQUIRED', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '给哪个参数传值，写参数的标识符，不带 $'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/argument' AND v.status = 'BUILTIN'),
    2, 'value', '值', 'REQUIRED', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '传入的值，按“值”的句法书写'
);
INSERT INTO type_field_check (field_id, seq, scope, form, content)
VALUES (
    (SELECT f.id FROM type_field f JOIN type_version v ON v.id = f.version_id JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/argument' AND v.status = 'BUILTIN' AND f.identifier = 'param'),
    1, 'SELF', 'BUILTIN', 'identifier_syntax'
);
INSERT INTO type_field_check (field_id, seq, scope, form, content)
VALUES (
    (SELECT f.id FROM type_field f JOIN type_version v ON v.id = f.version_id JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/argument' AND v.status = 'BUILTIN' AND f.identifier = 'value'),
    1, 'SELF', 'BUILTIN', 'argument_value_syntax'
);

-- children of def/core/check (BUILTIN)
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/check' AND v.status = 'BUILTIN'),
    1, 'scope', '作用对象', 'REQUIRED', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '对本身、每一项还是整体做校验'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/check' AND v.status = 'BUILTIN'),
    2, 'form', '写法', 'REQUIRED', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '自然语言或表达式'
);
INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description)
VALUES (
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/check' AND v.status = 'BUILTIN'),
    3, 'content', '内容', 'REQUIRED', NULL, NULL, 'TYPE', 'VERSION',
    (SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'), NULL, NULL,
    NULL, NULL,
    '校验的原文'
);
INSERT INTO type_field_check (field_id, seq, scope, form, content)
VALUES (
    (SELECT f.id FROM type_field f JOIN type_version v ON v.id = f.version_id JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/check' AND v.status = 'BUILTIN' AND f.identifier = 'scope'),
    1, 'SELF', 'EXPRESSION', '{scope} 属于 {"本身", "每项", "整体"}'
);
INSERT INTO type_field_check (field_id, seq, scope, form, content)
VALUES (
    (SELECT f.id FROM type_field f JOIN type_version v ON v.id = f.version_id JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/check' AND v.status = 'BUILTIN' AND f.identifier = 'form'),
    1, 'SELF', 'EXPRESSION', '{form} 属于 {"自然语言", "表达式"}'
);
INSERT INTO type_field_check (field_id, seq, scope, form, content)
VALUES (
    (SELECT f.id FROM type_field f JOIN type_version v ON v.id = f.version_id JOIN type_def d ON d.id = v.type_id WHERE d.full_name = 'def/core/check' AND v.status = 'BUILTIN' AND f.identifier = 'content'),
    1, 'SELF', 'BUILTIN', 'check_content_syntax'
);
