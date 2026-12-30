#!/usr/bin/env python3
"""核对用例文件，并生成覆盖矩阵（设计阶段的核对工具，不是产品代码）。

用法：
  python3 casecheck.py <用例目录> --coverage <coverage.md> [--write] [--reference --samples <docs/design/types>]

检查：
  1. 格式：外层的键、编号连续不重复、能力已登记、期望只有 ok 或 error 之一、错误码属于该能力；
  2. 覆盖矩阵：每个用例覆盖的格子都在矩阵里；矩阵的每个格子至少有一个用例（没有空格）；
  3. coverage.md 与用例文件一致（加 --write 时重新生成）；
  4. 加 --reference 时，用参考实现运行全部用例，结果必须与期望完全一致；
     句法能力的正例还要往返：由结果重新生成的文本与输入逐字相同；
     另外，交换格式样例中的全部表达式、定义句、传参的值，都必须能被参考实现解析。
"""
import glob
import json
import os
import sys
from collections import OrderedDict

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

# 能力及其错误码（docs/tests/README.md 第三节）
FORMAT_ERRORS = {"FORMAT_UNSUPPORTED", "FORMAT_KEY_MISSING", "FORMAT_KEY_UNKNOWN", "FORMAT_VALUE_INVALID",
                 "FORMAT_STRUCTURE_INVALID"}
CAPABILITIES = {
    "lex.identifier": {"IDENTIFIER_INVALID"},
    "lex.type": {"TYPE_INVALID"},
    "lex.def_position": {"DEF_POSITION_INVALID"},
    "lex.instance_position": {"INSTANCE_POSITION_INVALID"},
    "lex.material_position": {"MATERIAL_POSITION_INVALID"},
    "lex.literal": {"TIME_POINT_INVALID", "TIME_SPAN_INVALID", "RELATIVE_TIME_INVALID", "NUMBER_INVALID",
                    "BOOLEAN_INVALID", "TEXT_INVALID", "SET_INVALID"},
    "syntax.expression": {"EXPRESSION_INVALID"},
    "syntax.template": {"TEMPLATE_INVALID"},
    "syntax.template_display": {"TEMPLATE_INVALID", "SLOT_UNKNOWN"},
    "syntax.arg_value": {"ARG_VALUE_INVALID"},
    "syntax.expand_shorthand": {"SHORTHAND_INVALID"},
    "model.roundtrip": FORMAT_ERRORS,
    "model.catalog_lookup": {"TYPE_INVALID", "TYPE_NOT_FOUND"},
    "check.design": FORMAT_ERRORS,
    "db.roundtrip": FORMAT_ERRORS | {"REFERENCE_UNRESOLVED", "STORAGE_CONFLICT"},
    "db.lookup": {"TYPE_INVALID", "TYPE_NOT_FOUND"},
    "library.create_design": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                              "FORMAT_VALUE_INVALID", "DESIGN_NAME_RESERVED", "DESIGN_NAME_EXISTS",
                              "STORAGE_CONFLICT"},
    "library.abandon_design": {"DESIGN_NOT_FOUND", "DESIGN_NOT_OPEN"},
    "library.create_draft": FORMAT_ERRORS | {"TYPE_INVALID", "TYPE_BUILTIN", "DESIGN_NOT_FOUND", "DESIGN_NOT_OPEN",
                                             "DRAFT_ALREADY_EXISTS", "TYPE_NOT_FOUND", "TYPE_ALREADY_EXISTS",
                                             "REFERENCE_UNRESOLVED", "STORAGE_CONFLICT"},
    "library.save_draft": FORMAT_ERRORS | {"TYPE_BUILTIN", "DESIGN_NOT_FOUND", "DESIGN_NOT_OPEN", "DRAFT_NOT_FOUND",
                                           "REFERENCE_UNRESOLVED", "STORAGE_CONFLICT"},
    "library.delete_draft": {"TYPE_INVALID", "TYPE_BUILTIN", "DESIGN_NOT_FOUND", "DESIGN_NOT_OPEN", "DRAFT_NOT_FOUND"},
    "library.finalize": {"DESIGN_NOT_FOUND", "DESIGN_NOT_OPEN", "DESIGN_EMPTY", "STORAGE_CONFLICT"},
    "library.preview": {"DESIGN_NOT_FOUND", "DESIGN_NOT_OPEN", "DESIGN_EMPTY", "STORAGE_CONFLICT"},
    "library.deprecate": {"TYPE_INVALID", "TYPE_BUILTIN", "NOT_FINALIZED", "VERSION_NOT_FOUND"},
    "library.delete_version": {"TYPE_INVALID", "TYPE_BUILTIN", "NOT_FINALIZED", "VERSION_NOT_FOUND",
                               "VERSION_CANNOT_DELETE"},
    "library.export": {"DESIGN_NOT_FOUND", "DESIGN_NOT_OPEN", "DESIGN_EMPTY"},
    "library.import_preview": FORMAT_ERRORS | {"DESIGN_NAME_RESERVED", "DESIGN_NOT_OPEN", "DRAFT_ALREADY_EXISTS",
                                               "REFERENCE_UNRESOLVED", "STORAGE_CONFLICT"},
    "library.import": FORMAT_ERRORS | {"DESIGN_NAME_RESERVED", "DESIGN_NOT_OPEN", "DRAFT_ALREADY_EXISTS",
                                       "REFERENCE_UNRESOLVED", "STORAGE_CONFLICT", "IMPORT_PREVIEW_STALE"},
    "link.allocate_id": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_VALUE_INVALID"},
    "link.create_execution": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                              "IDENTIFIER_INVALID", "TYPE_INVALID", "TYPE_BUILTIN", "NOT_FINALIZED",
                              "VERSION_NOT_FOUND", "STORAGE_CONFLICT"},
    "link.get_execution": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                           "EXECUTION_ID_INVALID", "EXECUTION_NOT_FOUND"},
    "link.void_execution": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                            "FORMAT_VALUE_INVALID", "EXECUTION_ID_INVALID", "EXECUTION_NOT_FOUND",
                            "EXECUTION_ALREADY_ENDED"},
    "link.check": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                   "TYPE_INVALID", "TYPE_BUILTIN", "NOT_FINALIZED"},
    "link.prepare_execution": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                               "IDENTIFIER_INVALID", "TYPE_INVALID", "TYPE_BUILTIN", "NOT_FINALIZED",
                               "STORAGE_CONFLICT"},
    "link.get_plan": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                      "EXECUTION_ID_INVALID", "EXECUTION_NOT_FOUND", "PLAN_NOT_FOUND"},
    # 阶段 4：运行底座（4.1–4.6，共 23 个能力、222 项错误码映射）
    "src.register_doc": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                         "FORMAT_VALUE_INVALID", "EXECUTION_ID_INVALID", "MATERIAL_POSITION_INVALID",
                         "MATERIAL_CONTENT_EMPTY", "EXECUTION_NOT_FOUND", "MATERIAL_DOC_NOT_FOUND",
                         "MATERIAL_REPLACE_INVALID"},
    "src.read_doc": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                     "EXECUTION_ID_INVALID", "MATERIAL_POSITION_INVALID", "EXECUTION_NOT_FOUND",
                     "MATERIAL_DOC_NOT_FOUND", "MATERIAL_RANGE_OUT_OF_BOUNDS"},
    "src.list_docs": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                      "EXECUTION_ID_INVALID", "EXECUTION_NOT_FOUND"},
    "src.update_doc": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                       "EXECUTION_ID_INVALID", "MATERIAL_POSITION_INVALID", "MATERIAL_CONTENT_EMPTY",
                       "EXECUTION_NOT_FOUND", "MATERIAL_DOC_NOT_FOUND", "MATERIAL_DOC_IMMUTABLE"},
    "src.delete_doc": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                       "EXECUTION_ID_INVALID", "MATERIAL_POSITION_INVALID", "EXECUTION_NOT_FOUND",
                       "MATERIAL_DOC_NOT_FOUND", "MATERIAL_DOC_IMMUTABLE"},
    "inst.create_root": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                         "EXECUTION_ID_INVALID", "MATERIAL_POSITION_INVALID", "FORMAT_VALUE_INVALID",
                         "EXECUTION_NOT_FOUND", "ROOT_INSTANCE_ALREADY_EXISTS", "MATERIAL_DOC_NOT_FOUND",
                         "MATERIAL_RANGE_OUT_OF_BOUNDS"},
    "inst.create_child": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                          "FORMAT_VALUE_INVALID", "INSTANCE_ID_INVALID", "IDENTIFIER_INVALID",
                          "TYPE_INVALID", "MATERIAL_POSITION_INVALID", "INSTANCE_NOT_FOUND",
                          "INSTANCE_IMMUTABLE", "FIELD_NOT_DECLARED", "VERSION_NOT_FOUND",
                          "FIELD_KIND_MISMATCH", "MATERIAL_DOC_NOT_FOUND", "MATERIAL_RANGE_OUT_OF_BOUNDS",
                          "STORAGE_CONFLICT"},
    "inst.append_material": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                             "FORMAT_VALUE_INVALID", "INSTANCE_ID_INVALID", "MATERIAL_POSITION_INVALID",
                             "INSTANCE_NOT_FOUND", "INSTANCE_IMMUTABLE", "MATERIAL_DOC_NOT_FOUND",
                             "MATERIAL_RANGE_OUT_OF_BOUNDS"},
    "inst.put_field": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                       "FORMAT_VALUE_INVALID", "INSTANCE_ID_INVALID", "IDENTIFIER_INVALID",
                       "MATERIAL_POSITION_INVALID", "INSTANCE_POSITION_INVALID", "INSTANCE_NOT_FOUND",
                       "INSTANCE_IMMUTABLE", "FIELD_NOT_DECLARED", "FIELD_VALUE_INVALID",
                       "REFERENCE_TARGET_INVALID", "MATERIAL_DOC_NOT_FOUND", "MATERIAL_RANGE_OUT_OF_BOUNDS",
                       "STORAGE_CONFLICT"},
    "inst.complete": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                      "INSTANCE_ID_INVALID", "INSTANCE_NOT_FOUND", "INSTANCE_IMMUTABLE"},
    "inst.void_subtree": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                          "FORMAT_VALUE_INVALID", "INSTANCE_ID_INVALID", "INSTANCE_NOT_FOUND",
                          "INSTANCE_ALREADY_VOIDED", "STORAGE_CONFLICT"},
    "inst.get": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                 "INSTANCE_ID_INVALID", "INSTANCE_NOT_FOUND"},
    "eval.expression": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                        "FORMAT_VALUE_INVALID", "EXPRESSION_INVALID", "EVAL_BINDING_INVALID",
                        "EVAL_NAME_UNRESOLVED", "EVAL_TYPE_INVALID", "EVAL_PENDING_TYPE_INCOMPATIBLE"},
    "prob.table_config": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "PROBLEM_KIND_UNKNOWN"},
    "prob.record": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                    "FORMAT_VALUE_INVALID", "EXECUTION_ID_INVALID", "PROBLEM_KIND_UNKNOWN",
                    "INSTANCE_POSITION_INVALID", "DEF_POSITION_INVALID", "MATERIAL_POSITION_INVALID",
                    "EXPRESSION_INVALID", "PROBLEM_ID_INVALID", "EXECUTION_NOT_FOUND",
                    "INSTANCE_NOT_FOUND", "FIELD_NOT_DECLARED", "MATERIAL_DOC_NOT_FOUND",
                    "MATERIAL_RANGE_OUT_OF_BOUNDS", "PROBLEM_NOT_FOUND", "STORAGE_CONFLICT"},
    "prob.append_step": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                         "FORMAT_VALUE_INVALID", "EXECUTION_ID_INVALID", "PROBLEM_ID_INVALID",
                         "EXECUTION_NOT_FOUND", "PROBLEM_NOT_FOUND", "PROBLEM_ALREADY_RESOLVED",
                         "STORAGE_CONFLICT"},
    "prob.resolve": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                     "FORMAT_VALUE_INVALID", "EXECUTION_ID_INVALID", "PROBLEM_ID_INVALID",
                     "INSTANCE_POSITION_INVALID", "EXECUTION_NOT_FOUND", "PROBLEM_NOT_FOUND",
                     "PROBLEM_ALREADY_RESOLVED", "PROBLEM_TRANSITION_INVALID", "INSTANCE_NOT_FOUND",
                     "INSTANCE_IMMUTABLE", "FIELD_NOT_DECLARED", "STORAGE_CONFLICT"},
    "prob.get": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                 "EXECUTION_ID_INVALID", "PROBLEM_ID_INVALID", "EXECUTION_NOT_FOUND",
                 "PROBLEM_NOT_FOUND"},
    "prob.list": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                  "EXECUTION_ID_INVALID", "EXECUTION_NOT_FOUND"},
    "ai.validate_script": {"FORMAT_UNSUPPORTED", "FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN",
                           "FORMAT_KEY_MISSING", "FORMAT_VALUE_INVALID"},
    "ai.call": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                "FORMAT_VALUE_INVALID", "EXECUTION_ID_INVALID", "INSTANCE_POSITION_INVALID",
                "AI_CALL_KIND_UNSUPPORTED", "FAKE_AI_SCRIPT_INVALID", "EXECUTION_NOT_FOUND",
                "MODEL_INSTANCE_NOT_FOUND", "MODEL_INSTANCE_DISABLED", "FAKE_AI_NO_MATCH",
                "AI_INVOCATION_FAILED", "AI_OUTPUT_INVALID"},
    "ai.call_sequence": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                         "FORMAT_VALUE_INVALID", "EXECUTION_ID_INVALID", "INSTANCE_POSITION_INVALID",
                         "AI_CALL_KIND_UNSUPPORTED", "FAKE_AI_SCRIPT_INVALID", "EXECUTION_NOT_FOUND",
                         "MODEL_INSTANCE_NOT_FOUND", "MODEL_INSTANCE_DISABLED", "FAKE_AI_NO_MATCH",
                         "AI_INVOCATION_FAILED", "AI_OUTPUT_INVALID"},
    "src.locate_quote": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                         "EXECUTION_ID_INVALID", "MATERIAL_POSITION_INVALID", "QUOTE_INVALID",
                         "EXECUTION_NOT_FOUND", "MATERIAL_DOC_NOT_FOUND", "MATERIAL_RANGE_OUT_OF_BOUNDS",
                         "QUOTE_NOT_FOUND", "QUOTE_AMBIGUOUS"},
    # 阶段 5：最小抽取闭环（5.1–5.8，共 13 个能力、207 项错误码映射）
    "run.start_skeleton": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                           "FORMAT_VALUE_INVALID", "EXECUTION_ID_INVALID", "MATERIAL_POSITION_INVALID",
                           "MATERIAL_CONTENT_EMPTY", "STEP_SCRIPT_INVALID", "EXECUTION_NOT_FOUND",
                           "PLAN_NOT_FOUND", "EXECUTION_STATE_INVALID", "ENTRY_PARAMS_UNBOUND",
                           "MATERIAL_DOC_NOT_FOUND", "MATERIAL_RANGE_OUT_OF_BOUNDS",
                           "STEP_SCRIPT_NO_MATCH", "STORAGE_CONFLICT"},
    "run.resume_skeleton": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                            "EXECUTION_ID_INVALID", "STEP_SCRIPT_INVALID", "EXECUTION_NOT_FOUND",
                            "PLAN_NOT_FOUND", "EXECUTION_STATE_INVALID", "ROOT_INSTANCE_NOT_FOUND",
                            "STEP_SCRIPT_NO_MATCH", "STORAGE_CONFLICT"},
    "run.get_state": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                      "EXECUTION_ID_INVALID", "EXECUTION_NOT_FOUND"},
    "unit.value_field": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                         "FORMAT_VALUE_INVALID", "INSTANCE_ID_INVALID", "IDENTIFIER_INVALID",
                         "PARAM_BINDING_INVALID", "FAKE_AI_SCRIPT_INVALID", "INSTANCE_NOT_FOUND",
                         "INSTANCE_IMMUTABLE", "FIELD_NOT_DECLARED", "FIELD_KIND_MISMATCH",
                         "FIELD_NOT_PENDING", "INSTANCE_MATERIAL_EMPTY", "MODEL_INSTANCE_NOT_FOUND",
                         "MODEL_INSTANCE_DISABLED", "FAKE_AI_NO_MATCH", "AI_INVOCATION_FAILED",
                         "AI_OUTPUT_INVALID", "STORAGE_CONFLICT"},
    "unit.composite_field": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                             "FORMAT_VALUE_INVALID", "INSTANCE_ID_INVALID", "IDENTIFIER_INVALID",
                             "PARAM_BINDING_INVALID", "FAKE_AI_SCRIPT_INVALID", "INSTANCE_NOT_FOUND",
                             "INSTANCE_IMMUTABLE", "FIELD_NOT_DECLARED", "FIELD_KIND_MISMATCH",
                             "FIELD_NOT_PENDING", "DEPENDENCY_NOT_READY", "INSTANCE_MATERIAL_EMPTY",
                             "MODEL_INSTANCE_NOT_FOUND", "MODEL_INSTANCE_DISABLED", "FAKE_AI_NO_MATCH",
                             "AI_INVOCATION_FAILED", "AI_OUTPUT_INVALID", "STORAGE_CONFLICT"},
    "unit.list_field": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                        "FORMAT_VALUE_INVALID", "INSTANCE_ID_INVALID", "IDENTIFIER_INVALID",
                        "PARAM_BINDING_INVALID", "FAKE_AI_SCRIPT_INVALID", "INSTANCE_NOT_FOUND",
                        "INSTANCE_IMMUTABLE", "FIELD_NOT_DECLARED", "FIELD_KIND_MISMATCH",
                        "FIELD_NOT_PENDING", "DEPENDENCY_NOT_READY", "INSTANCE_MATERIAL_EMPTY",
                        "MODEL_INSTANCE_NOT_FOUND", "MODEL_INSTANCE_DISABLED", "FAKE_AI_NO_MATCH",
                        "AI_INVOCATION_FAILED", "AI_OUTPUT_INVALID", "STORAGE_CONFLICT"},
    "unit.ref_field": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                       "FORMAT_VALUE_INVALID", "INSTANCE_ID_INVALID", "IDENTIFIER_INVALID",
                       "PARAM_BINDING_INVALID", "FAKE_AI_SCRIPT_INVALID", "INSTANCE_NOT_FOUND",
                       "INSTANCE_IMMUTABLE", "FIELD_NOT_DECLARED", "FIELD_KIND_MISMATCH",
                       "FIELD_NOT_PENDING", "DEPENDENCY_NOT_READY", "INSTANCE_MATERIAL_EMPTY",
                       "MODEL_INSTANCE_NOT_FOUND", "MODEL_INSTANCE_DISABLED", "FAKE_AI_NO_MATCH",
                       "AI_INVOCATION_FAILED", "AI_OUTPUT_INVALID", "STORAGE_CONFLICT"},
    "unit.type_check": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                        "FORMAT_VALUE_INVALID", "INSTANCE_ID_INVALID", "PARAM_BINDING_INVALID",
                        "FAKE_AI_SCRIPT_INVALID", "INSTANCE_NOT_FOUND", "INSTANCE_IMMUTABLE",
                        "CHECK_NOT_DECLARED", "INSTANCE_MATERIAL_EMPTY", "MODEL_INSTANCE_NOT_FOUND",
                        "MODEL_INSTANCE_DISABLED", "FAKE_AI_NO_MATCH", "AI_INVOCATION_FAILED",
                        "AI_OUTPUT_INVALID", "STORAGE_CONFLICT"},
    "unit.regenerate": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                        "FORMAT_VALUE_INVALID", "INSTANCE_ID_INVALID", "PROBLEM_ID_INVALID",
                        "PARAM_BINDING_INVALID", "FAKE_AI_SCRIPT_INVALID", "INSTANCE_NOT_FOUND",
                        "INSTANCE_ALREADY_VOIDED", "PROBLEM_NOT_FOUND", "INSTANCE_MATERIAL_EMPTY",
                        "MODEL_INSTANCE_NOT_FOUND", "MODEL_INSTANCE_DISABLED", "FAKE_AI_NO_MATCH",
                        "AI_INVOCATION_FAILED", "AI_OUTPUT_INVALID", "STORAGE_CONFLICT"},
    "unit.render": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                    "INSTANCE_ID_INVALID", "INSTANCE_NOT_FOUND"},
    "unit.reconstruct": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                         "FORMAT_VALUE_INVALID", "INSTANCE_ID_INVALID", "PARAM_BINDING_INVALID",
                         "FAKE_AI_SCRIPT_INVALID", "INSTANCE_NOT_FOUND", "INSTANCE_IMMUTABLE",
                         "INSTANCE_MATERIAL_EMPTY", "MODEL_INSTANCE_NOT_FOUND", "MODEL_INSTANCE_DISABLED",
                         "FAKE_AI_NO_MATCH", "AI_INVOCATION_FAILED", "AI_OUTPUT_INVALID",
                         "STORAGE_CONFLICT"},
    "run.execute": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                    "FORMAT_VALUE_INVALID", "EXECUTION_ID_INVALID", "MATERIAL_POSITION_INVALID",
                    "MATERIAL_CONTENT_EMPTY", "FAKE_AI_SCRIPT_INVALID", "EXECUTION_NOT_FOUND",
                    "PLAN_NOT_FOUND", "EXECUTION_STATE_INVALID", "ENTRY_PARAMS_UNBOUND",
                    "MATERIAL_DOC_NOT_FOUND", "MATERIAL_RANGE_OUT_OF_BOUNDS",
                    "MODEL_INSTANCE_NOT_FOUND", "MODEL_INSTANCE_DISABLED", "FAKE_AI_NO_MATCH",
                    "AI_INVOCATION_FAILED", "AI_OUTPUT_INVALID", "STORAGE_CONFLICT"},
    "run.resume": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                   "FORMAT_VALUE_INVALID", "EXECUTION_ID_INVALID", "FAKE_AI_SCRIPT_INVALID",
                   "EXECUTION_NOT_FOUND", "PLAN_NOT_FOUND", "EXECUTION_STATE_INVALID",
                   "ROOT_INSTANCE_NOT_FOUND", "MODEL_INSTANCE_NOT_FOUND", "MODEL_INSTANCE_DISABLED",
                   "FAKE_AI_NO_MATCH", "AI_INVOCATION_FAILED", "AI_OUTPUT_INVALID",
                   "STORAGE_CONFLICT"},
    # 阶段 6：异常修补与人工交互（6.1–6.4，共 7 个新增能力、137 项错误码映射）
    "unit.lookup": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                    "INSTANCE_ID_INVALID", "IDENTIFIER_INVALID", "PARAM_BINDING_INVALID",
                    "FORMAT_VALUE_INVALID", "FAKE_AI_SCRIPT_INVALID", "INSTANCE_NOT_FOUND",
                    "INSTANCE_IMMUTABLE", "FIELD_NOT_DECLARED", "FIELD_KIND_MISMATCH",
                    "FIELD_NOT_PENDING", "DEPENDENCY_NOT_READY", "INSTANCE_MATERIAL_EMPTY",
                    "MODEL_INSTANCE_NOT_FOUND", "MODEL_INSTANCE_DISABLED", "FAKE_AI_NO_MATCH",
                    "AI_INVOCATION_FAILED", "AI_OUTPUT_INVALID", "STORAGE_CONFLICT"},
    "unit.guide_question": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                            "EXECUTION_ID_INVALID", "PARAM_BINDING_INVALID", "FORMAT_VALUE_INVALID",
                            "FAKE_AI_SCRIPT_INVALID", "EXECUTION_NOT_FOUND", "EXECUTION_STATE_INVALID",
                            "ROOT_INSTANCE_NOT_FOUND", "NO_GUIDANCE_PENDING", "MODEL_INSTANCE_NOT_FOUND",
                            "MODEL_INSTANCE_DISABLED", "FAKE_AI_NO_MATCH", "AI_INVOCATION_FAILED",
                            "AI_OUTPUT_INVALID", "STORAGE_CONFLICT"},
    "unit.impact_scope": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                          "INSTANCE_ID_INVALID", "PROBLEM_ID_INVALID", "IDENTIFIER_INVALID",
                          "MATERIAL_POSITION_INVALID", "FORMAT_VALUE_INVALID", "FAKE_AI_SCRIPT_INVALID",
                          "INSTANCE_NOT_FOUND", "INSTANCE_IMMUTABLE", "PROBLEM_NOT_FOUND",
                          "PROBLEM_NOT_AWAITING_GUIDE", "FIELD_NOT_DECLARED", "MATERIAL_DOC_NOT_FOUND",
                          "MODEL_INSTANCE_NOT_FOUND", "MODEL_INSTANCE_DISABLED", "FAKE_AI_NO_MATCH",
                          "AI_INVOCATION_FAILED", "AI_OUTPUT_INVALID", "STORAGE_CONFLICT"},
    "run.answer_local": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                         "EXECUTION_ID_INVALID", "PROBLEM_ID_INVALID", "IDENTIFIER_INVALID",
                         "MATERIAL_CONTENT_EMPTY", "FORMAT_VALUE_INVALID", "FAKE_AI_SCRIPT_INVALID",
                         "EXECUTION_NOT_FOUND", "PLAN_NOT_FOUND", "EXECUTION_STATE_INVALID",
                         "ROOT_INSTANCE_NOT_FOUND", "NO_GUIDANCE_PENDING", "PROBLEM_NOT_FOUND",
                         "PROBLEM_NOT_AWAITING_GUIDE", "FIELD_NOT_DECLARED", "MODEL_INSTANCE_NOT_FOUND",
                         "MODEL_INSTANCE_DISABLED", "FAKE_AI_NO_MATCH", "AI_INVOCATION_FAILED",
                         "AI_OUTPUT_INVALID", "STORAGE_CONFLICT"},
    "run.mark_missing_temp": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                              "EXECUTION_ID_INVALID", "PROBLEM_ID_INVALID", "FORMAT_VALUE_INVALID",
                              "FAKE_AI_SCRIPT_INVALID", "EXECUTION_NOT_FOUND", "PLAN_NOT_FOUND",
                              "EXECUTION_STATE_INVALID", "ROOT_INSTANCE_NOT_FOUND", "NO_GUIDANCE_PENDING",
                              "PROBLEM_NOT_FOUND", "PROBLEM_NOT_AWAITING_GUIDE", "MODEL_INSTANCE_NOT_FOUND",
                              "MODEL_INSTANCE_DISABLED", "FAKE_AI_NO_MATCH", "AI_INVOCATION_FAILED",
                              "AI_OUTPUT_INVALID", "STORAGE_CONFLICT"},
    "run.answer_with_impact": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                               "EXECUTION_ID_INVALID", "PROBLEM_ID_INVALID", "IDENTIFIER_INVALID",
                               "MATERIAL_CONTENT_EMPTY", "FORMAT_VALUE_INVALID", "FAKE_AI_SCRIPT_INVALID",
                               "EXECUTION_NOT_FOUND", "PLAN_NOT_FOUND", "EXECUTION_STATE_INVALID",
                               "ROOT_INSTANCE_NOT_FOUND", "NO_GUIDANCE_PENDING", "PROBLEM_NOT_FOUND",
                               "PROBLEM_NOT_AWAITING_GUIDE", "FIELD_NOT_DECLARED", "MODEL_INSTANCE_NOT_FOUND",
                               "MODEL_INSTANCE_DISABLED", "FAKE_AI_NO_MATCH", "AI_INVOCATION_FAILED",
                               "AI_OUTPUT_INVALID", "STORAGE_CONFLICT"},
    "run.confirm_missing_temp": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                                 "EXECUTION_ID_INVALID", "INSTANCE_POSITION_INVALID", "DEF_POSITION_INVALID",
                                 "FORMAT_VALUE_INVALID", "EXECUTION_NOT_FOUND", "PLAN_NOT_FOUND",
                                 "EXECUTION_STATE_INVALID", "ROOT_INSTANCE_NOT_FOUND", "MISSING_CONFIRMATION_STALE"},
}
STAGE4_LAYERS = {"src", "inst", "eval", "prob", "ai"}
STAGE4_STATELESS_CAPS = {"eval.expression", "prob.table_config", "ai.validate_script"}
STAGE5_LAYERS = {"unit", "run"}
RULES = {"S1", "S3", "S5", "S6", "S7", "S8", "S9", "S10", "S11", "S12", "S15", "S16", "S19", "S20", "V3", "V6"}
TOP_KEYS = ["format", "group", "title", "spec_version", "matrix", "cases"]
CASE_KEYS = ["id", "capability", "covers", "title", "input", "expect"]

problems = []


def report(where, msg):
    problems.append(f"{where}\t{msg}")


def load_groups(case_dir):
    groups = []
    for path in sorted(glob.glob(os.path.join(case_dir, "TC-*.json"))):
        with open(path, encoding="utf-8") as fh:
            raw = fh.read()
        data = json.loads(raw, object_pairs_hook=OrderedDict)
        if json.dumps(data, ensure_ascii=False, indent=2) + "\n" != raw:
            report(os.path.basename(path), "不是规范写法（2 空格缩进、中文不转义、结尾换行）")
        groups.append(data)
    return groups


def _check_error_list(cid, errs):
    if not isinstance(errs, list):
        report(cid, f"errors 必须是数组：{errs}")
        return
    for e in errs:
        if list(e.keys()) != ["rule", "at"] or e["rule"] not in RULES:
            report(cid, f"报错写法不对：{e}")
        elif "error" in __import__("reference_lex").def_position(e["at"]):
            report(cid, f"报错位置不是合法的定义位置：{e['at']}")
    if errs != sorted(errs, key=lambda e: (e["rule"], e["at"])):
        report(cid, "报错清单要按（规则，位置）排序")


def _check_link_execution_summary(cid, ex):
    full_order = [
        "execution_id", "root_instance_id", "stage", "entry_type",
        "status", "outcome", "superseded_by",
    ]
    if not isinstance(ex, dict):
        report(cid, f"execution 必须是对象：{ex}")
        return
    expected_keys = [k for k in full_order if k in ex]
    if list(ex.keys()) != expected_keys or not {"execution_id", "root_instance_id", "stage", "entry_type", "status"} <= set(ex.keys()):
        report(cid, f"execution 的键或顺序不对：{list(ex.keys())}")


def _check_link_problems(cid, probs):
    lex = __import__("reference_lex")
    if not isinstance(probs, list) or not probs:
        report(cid, f"链接未通过时 problems 必须是非空数组：{probs}")
        return
    sort_keys = []
    for p in probs:
        if not isinstance(p, dict):
            report(cid, f"链接问题必须是对象：{p}")
            return
        rule = p.get("rule")
        if rule == "L1":
            if (list(p.keys()) != ["rule", "kind", "at", "target", "hand_to", "outcome"]
                    or p["kind"] != "版本不可用" or p["hand_to"] != "设计" or p["outcome"] != "执行未开始"):
                report(cid, f"L1 链接问题键或固定值不对：{p}")
                return
            if not isinstance(p["at"], str) or "error" in lex.def_position(p["at"]):
                report(cid, f"L1 问题位置不是合法的定义位置：{p['at']}")
                return
            if not isinstance(p["target"], str) or not p["target"]:
                report(cid, f"L1 问题 target 不合法：{p['target']}")
                return
            sort_keys.append(("L1", p["at"], p["target"]))
        elif rule == "L2":
            if (list(p.keys()) != ["rule", "kind", "at", "conflict_type", "versions", "hand_to", "outcome"]
                    or p["kind"] != "版本冲突" or p["hand_to"] != "设计" or p["outcome"] != "执行未开始"):
                report(cid, f"L2 链接问题键或固定值不对：{p}")
                return
            dp = lex.def_position(p["at"]) if isinstance(p["at"], str) else {"error": 1}
            if "error" in dp or "member" in dp["ok"]:
                report(cid, f"L2 问题位置须为入口类型本身：{p['at']}")
                return
            ct = lex.type_ref(p["conflict_type"]) if isinstance(p["conflict_type"], str) else {"error": 1}
            if "error" in ct or ct["ok"]["kind"] != "static" or "version" in ct["ok"]:
                report(cid, f"L2 问题 conflict_type 须为不带版本的静态类型名：{p['conflict_type']}")
                return
            vers = p["versions"]
            if (not isinstance(vers, list) or len(vers) < 2
                    or not all(isinstance(v, int) and not isinstance(v, bool) and v >= 1 for v in vers)
                    or vers != sorted(set(vers))):
                report(cid, f"L2 问题 versions 须为至少两项的严格升序版本号数组：{vers}")
                return
            sort_keys.append(("L2", p["at"], p["conflict_type"]))
        else:
            report(cid, f"未知的链接问题规则：{p}")
            return
    if sort_keys != sorted(sort_keys) or len(sort_keys) != len(set(sort_keys)):
        report(cid, "链接问题清单须按 (rule, at, target/conflict_type) 严格升序排列且去重")


def _check_ordered_obj(cid, where, obj, full_order, required_keys):
    if not isinstance(obj, dict):
        report(cid, f"{where} 必须是对象：{obj}")
        return False
    for k, v in obj.items():
        if v is None:
            report(cid, f"{where}.{k} 不能为 null")
            return False
    allowed = set(full_order)
    if not set(obj.keys()) <= allowed:
        report(cid, f"{where} 含未知键：{sorted(set(obj.keys()) - allowed)}")
        return False
    if not set(required_keys) <= set(obj.keys()):
        report(cid, f"{where} 缺少必填键：{sorted(set(required_keys) - set(obj.keys()))}")
        return False
    expected_keys = [k for k in full_order if k in obj]
    if list(obj.keys()) != expected_keys:
        report(cid, f"{where} 键顺序不合规范，实际 {list(obj.keys())}，期望 {expected_keys}")
        return False
    return True


def _check_extraction_result_snapshot(cid, where, er, is_list):
    prefix = ["item_seq", "item_id", "item_position"] if is_list else []
    full_order = prefix + [
        "value_kind", "value", "child_instance_id", "ref_position", "ref_target_id",
        "source", "status", "blocked_by_problem", "provided_by", "provide_when",
    ]
    req = set(prefix) | {"value_kind", "source", "status"}
    if not _check_ordered_obj(cid, where, er, full_order, req):
        return
    vk = er["value_kind"]
    if vk == "字面量":
        if "value" not in er or any(k in er for k in ("child_instance_id", "ref_position", "ref_target_id")):
            report(cid, f"{where} 字面量载荷键不合规范：{list(er.keys())}")
    elif vk in ("下层实例", "定义数据"):
        if "child_instance_id" not in er or any(k in er for k in ("value", "ref_position", "ref_target_id")):
            report(cid, f"{where} {vk} 载荷键不合规范：{list(er.keys())}")
    elif vk == "引用":
        if not ("ref_position" in er and "ref_target_id" in er) or any(k in er for k in ("value", "child_instance_id")):
            report(cid, f"{where} 引用载荷键不合规范：{list(er.keys())}")
    else:
        report(cid, f"{where}.value_kind 不合法：{vk}")

    src = er["source"]
    if _check_ordered_obj(cid, f"{where}.source", src, ["kind", "basis_positions", "materials"], {"kind", "materials"}):
        if ("basis_positions" in src) != (src.get("kind") == "推断"):
            report(cid, f"{where}.source.basis_positions 条件键与 kind 不一致：{src}")
        if not isinstance(src.get("materials"), list) or not src["materials"]:
            report(cid, f"{where}.source.materials 必须是非空数组")

    st = er["status"]
    if ("blocked_by_problem" in er) != (st == "受阻"):
        report(cid, f"{where}.blocked_by_problem 条件键与 status={st!r} 不一致")
    if ("provided_by" in er) != (st == "暂缺") or ("provide_when" in er) != (st == "暂缺"):
        report(cid, f"{where} 暂缺条件键与 status={st!r} 不一致")


def _check_instance_snapshot(cid, where, snap):
    full_order = [
        "instance_id", "execution_id", "position", "node_kind", "type_kind", "type",
        "parent_instance_id", "parent_field", "item_seq",
        "status", "voided", "void_reason", "voided_by",
        "materials", "fields",
    ]
    req = {
        "instance_id", "execution_id", "position", "node_kind", "type_kind", "type",
        "status", "voided", "materials", "fields",
    }
    if not _check_ordered_obj(cid, where, snap, full_order, req):
        return
    if ("parent_instance_id" in snap) != ("parent_field" in snap):
        report(cid, f"{where} parent_instance_id 与 parent_field 必须同时出现或同时省略")
    if "item_seq" in snap and "parent_instance_id" not in snap:
        report(cid, f"{where} 根实例不应含 item_seq")
    is_voided = snap["voided"]
    if not isinstance(is_voided, bool) or ("void_reason" in snap) != is_voided or ("voided_by" in snap and not is_voided):
        report(cid, f"{where} voided 与 void_reason/voided_by 条件键不一致")
    if not isinstance(snap["materials"], list):
        report(cid, f"{where}.materials 必须是数组")
    else:
        for m_i, m in enumerate(snap["materials"]):
            _check_ordered_obj(cid, f"{where}.materials[{m_i}]", m, ["position", "source"], {"position", "source"})
    if not isinstance(snap["fields"], list) or not snap["fields"]:
        report(cid, f"{where}.fields 必须是非空数组")
    else:
        f_order = [
            "field", "quantity", "status", "blocked_by_problem",
            "provided_by", "provide_when", "result", "items",
        ]
        for f_i, f in enumerate(snap["fields"]):
            fw = f"{where}.fields[{f_i}]"
            if not _check_ordered_obj(cid, fw, f, f_order, {"field", "quantity", "status"}):
                continue
            fst = f["status"]
            if ("blocked_by_problem" in f) != (fst == "受阻"):
                report(cid, f"{fw}.blocked_by_problem 条件键与 status={fst!r} 不一致")
            if ("provided_by" in f) != (fst == "暂缺") or ("provide_when" in f) != (fst == "暂缺"):
                report(cid, f"{fw} 暂缺条件键与 status={fst!r} 不一致")
            if f["quantity"] == "列表":
                if "result" in f or "items" not in f or not isinstance(f["items"], list):
                    report(cid, f"{fw} 列表字段必须含 items 数组且不含 result")
                else:
                    for it_i, it in enumerate(f["items"]):
                        _check_extraction_result_snapshot(cid, f"{fw}.items[{it_i}]", it, is_list=True)
            else:
                if "items" in f:
                    report(cid, f"{fw} 非列表字段不能含 items")
                if "result" in f:
                    _check_extraction_result_snapshot(cid, f"{fw}.result", f["result"], is_list=False)


def _check_problem_config_snapshot(cid, where, cfg):
    full_order = [
        "kind", "phase", "default_action", "default_treatment",
        "hand_to", "blocks_field", "target_field_status", "handler_registered",
    ]
    req = {
        "kind", "phase", "default_action", "default_treatment",
        "hand_to", "blocks_field", "handler_registered",
    }
    if not _check_ordered_obj(cid, where, cfg, full_order, req):
        return
    if ("target_field_status" in cfg) != (cfg.get("blocks_field") is True):
        report(cid, f"{where}.target_field_status 条件键与 blocks_field 不一致")


def _check_problem_snapshot(cid, where, prob):
    full_order = [
        "problem_id", "problem_no", "execution_id", "kind", "position_kind", "position",
        "candidate_sources", "found_at", "judgment", "cause_problem_id",
        "steps", "hand_to", "outcome",
    ]
    req = {
        "problem_id", "problem_no", "execution_id", "kind",
        "position_kind", "position", "found_at", "judgment", "steps",
    }
    if not _check_ordered_obj(cid, where, prob, full_order, req):
        return
    if "candidate_sources" in prob and (not isinstance(prob["candidate_sources"], list) or not prob["candidate_sources"]):
        report(cid, f"{where}.candidate_sources 若写出必须是非空数组")
    fa = prob["found_at"]
    if not isinstance(fa, dict) or fa.get("kind") not in ("校验", "核验"):
        report(cid, f"{where}.found_at.kind 不合法：{fa}")
    elif fa["kind"] == "校验":
        _check_ordered_obj(cid, f"{where}.found_at", fa, ["kind", "position", "check_text"], {"kind", "position"})
    else:
        _check_ordered_obj(cid, f"{where}.found_at", fa, ["kind", "name"], {"kind", "name"})

    jg = prob["judgment"]
    if not isinstance(jg, dict) or jg.get("kind") not in ("系统计算", "判断"):
        report(cid, f"{where}.judgment.kind 不合法：{jg}")
    elif jg["kind"] == "系统计算":
        _check_ordered_obj(cid, f"{where}.judgment", jg, ["kind", "expression", "result"], {"kind", "expression", "result"})
    else:
        if _check_ordered_obj(cid, f"{where}.judgment", jg, ["kind", "conclusion", "evidence", "reason"], {"kind", "conclusion", "reason"}):
            if "evidence" in jg and (not isinstance(jg["evidence"], list) or not jg["evidence"]):
                report(cid, f"{where}.judgment.evidence 若写出必须是非空数组")

    if not isinstance(prob["steps"], list):
        report(cid, f"{where}.steps 必须是数组")
    else:
        for s_i, stp in enumerate(prob["steps"]):
            _check_ordered_obj(cid, f"{where}.steps[{s_i}]", stp, ["step_no", "action", "result"], {"step_no", "action", "result"})


def _check_field_state_summary(cid, where, sm):
    full_order = [
        "instance_id", "field", "position", "status",
        "blocked_by_problem", "provided_by", "provide_when",
    ]
    if not _check_ordered_obj(cid, where, sm, full_order, {"instance_id", "field", "position", "status"}):
        return
    st = sm["status"]
    if ("blocked_by_problem" in sm) != (st == "受阻"):
        report(cid, f"{where}.blocked_by_problem 条件键与 status={st!r} 不一致")
    if ("provided_by" in sm) != (st == "暂缺") or ("provide_when" in sm) != (st == "暂缺"):
        report(cid, f"{where} 暂缺条件键与 status={st!r} 不一致")


def _check_ai_call_result_snapshot(cid, where, res_obj):
    full_order = ["call_kind", "model_instance", "prompt_version", "fingerprint", "cache_hit", "output"]
    if not _check_ordered_obj(cid, where, res_obj, full_order, set(full_order)):
        return
    if not isinstance(res_obj["cache_hit"], bool):
        report(cid, f"{where}.cache_hit 必须是布尔值")
    ck = res_obj["call_kind"]
    out = res_obj["output"]
    if not isinstance(out, dict):
        report(cid, f"{where}.output 必须是对象：{out}")
        return

    if ck in ("抽取", "选择", "定位出处"):
        if not isinstance(out.get("found"), bool):
            report(cid, f"{where}.output.found 必须是布尔值：{out}")
        elif out["found"] is True:
            if ck == "抽取":
                _check_ordered_obj(cid, f"{where}.output", out, ["found", "value", "quote"], {"found", "value", "quote"})
            elif ck == "选择":
                _check_ordered_obj(cid, f"{where}.output", out, ["found", "selected", "quote"], {"found", "selected", "quote"})
            else:
                if "quotes" in out and "quote" not in out:
                    if _check_ordered_obj(cid, f"{where}.output", out, ["found", "quotes"], {"found", "quotes"}):
                        if not isinstance(out["quotes"], list) or not out["quotes"]:
                            report(cid, f"{where}.output.quotes 必须是非空数组")
                else:
                    _check_ordered_obj(cid, f"{where}.output", out, ["found", "quote"], {"found", "quote"})
        else:
            if _check_ordered_obj(cid, f"{where}.output", out, ["found", "result"], {"found", "result"}):
                if out["result"] != "没有":
                    report(cid, f"{where}.output.result 在 found==false 时必须为 '没有'")
    elif ck == "列项":
        if _check_ordered_obj(cid, f"{where}.output", out, ["items"], {"items"}):
            if not isinstance(out["items"], list):
                report(cid, f"{where}.output.items 必须是数组")
            else:
                for it_i, it in enumerate(out["items"]):
                    if isinstance(it, dict) and "quotes" in it and "quote" not in it:
                        if _check_ordered_obj(cid, f"{where}.output.items[{it_i}]", it, ["quotes"], {"quotes"}):
                            if not isinstance(it["quotes"], list) or not it["quotes"]:
                                report(cid, f"{where}.output.items[{it_i}].quotes 必须是非空数组")
                    else:
                        _check_ordered_obj(cid, f"{where}.output.items[{it_i}]", it, ["quote"], {"quote"})
    elif ck == "列全核验":
        c_order = ["complete", "missing_items", "explicit_more_quote", "has_duplicate", "duplicate_groups", "reason"]
        if _check_ordered_obj(cid, f"{where}.output", out, c_order, {"complete", "has_duplicate", "reason"}):
            comp = out["complete"]
            hdup = out["has_duplicate"]
            if not isinstance(comp, bool) or not isinstance(hdup, bool):
                report(cid, f"{where}.output 的 complete 与 has_duplicate 必须是布尔值")
            else:
                if comp is True and ("missing_items" in out or "explicit_more_quote" in out):
                    report(cid, f"{where}.output 在 complete==true 时不能含 missing_items 或 explicit_more_quote")
                if comp is False and "missing_items" not in out and "explicit_more_quote" not in out:
                    report(cid, f"{where}.output 在 complete==false 时必须含 missing_items 或 explicit_more_quote")
                if "missing_items" in out:
                    if not isinstance(out["missing_items"], list) or not out["missing_items"]:
                        report(cid, f"{where}.output.missing_items 必须是非空数组")
                    else:
                        for m_i, m_it in enumerate(out["missing_items"]):
                            _check_ordered_obj(
                                cid, f"{where}.output.missing_items[{m_i}]", m_it,
                                ["description", "quote"], {"description", "quote"},
                            )
                if ("duplicate_groups" in out) != (hdup is True):
                    report(cid, f"{where}.output.duplicate_groups 条件键与 has_duplicate 不一致")
                elif "duplicate_groups" in out and (not isinstance(out["duplicate_groups"], list) or not out["duplicate_groups"]):
                    report(cid, f"{where}.output.duplicate_groups 必须是非空数组")
    elif ck == "字段校验（自然语言）":
        if _check_ordered_obj(cid, f"{where}.output", out, ["conclusion", "evidence_quotes", "reason"], {"conclusion", "evidence_quotes", "reason"}):
            if out["conclusion"] not in ("是", "否") or not isinstance(out["evidence_quotes"], list):
                report(cid, f"{where}.output 的 conclusion 或 evidence_quotes 不合规范")
    elif ck == "类型校验（自然语言）":
        conc = out.get("conclusion")
        if conc == "是":
            _check_ordered_obj(cid, f"{where}.output", out, ["conclusion", "reason"], {"conclusion", "reason"})
        elif conc == "否":
            if _check_ordered_obj(
                cid, f"{where}.output", out,
                ["conclusion", "involved_fields", "evidence_quotes", "reason"],
                {"conclusion", "involved_fields", "reason"},
            ):
                if not isinstance(out["involved_fields"], list) or not out["involved_fields"]:
                    report(cid, f"{where}.output.involved_fields 必须是非空数组")
                if "evidence_quotes" in out and (not isinstance(out["evidence_quotes"], list) or not out["evidence_quotes"]):
                    report(cid, f"{where}.output.evidence_quotes 若写出必须是非空数组")
        else:
            report(cid, f"{where}.output.conclusion 取值不合法：{conc!r}")
    elif ck == "还原检查":
        if _check_ordered_obj(cid, f"{where}.output", out, ["covered", "omitted", "unassigned"], {"covered", "omitted", "unassigned"}):
            if not all(isinstance(out[k], list) for k in ("covered", "omitted", "unassigned")):
                report(cid, f"{where}.output 的 covered/omitted/unassigned 必须是数组")
            else:
                for c_i, c_it in enumerate(out["covered"]):
                    _check_ordered_obj(cid, f"{where}.output.covered[{c_i}]", c_it, ["field", "quote"], {"field"})
                for o_i, o_it in enumerate(out["omitted"]):
                    _check_ordered_obj(cid, f"{where}.output.omitted[{o_i}]", o_it, ["field", "quote", "reason"], {"field", "quote", "reason"})
                for u_i, u_it in enumerate(out["unassigned"]):
                    _check_ordered_obj(cid, f"{where}.output.unassigned[{u_i}]", u_it, ["quote", "reason"], {"quote", "reason"})
    elif ck in ("回查核验（归属）", "推断核验"):
        if _check_ordered_obj(cid, f"{where}.output", out, ["conclusion", "reason"], {"conclusion", "reason"}):
            if out["conclusion"] not in ("是", "否"):
                report(cid, f"{where}.output.conclusion 取值不合法：{out['conclusion']!r}")
    elif ck == "推断":
        if not isinstance(out.get("found"), bool):
            report(cid, f"{where}.output.found 必须是布尔值：{out}")
        elif out["found"] is False:
            if _check_ordered_obj(cid, f"{where}.output", out, ["found", "result"], {"found", "result"}):
                if out["result"] != "没有":
                    report(cid, f"{where}.output.result 在 found==false 时必须为 '没有'")
        else:
            val_k = "selected" if ("selected" in out and "value" not in out) else "value"
            inf_order = ["found", val_k, "basis_fields", "evidence_quotes", "reasoning"]
            if _check_ordered_obj(cid, f"{where}.output", out, inf_order, set(inf_order)):
                if not isinstance(out["basis_fields"], list):
                    report(cid, f"{where}.output.basis_fields 必须是数组")
                if not isinstance(out["evidence_quotes"], list) or not out["evidence_quotes"]:
                    report(cid, f"{where}.output.evidence_quotes 必须是非空数组")
    elif ck == "生成引导问题":
        if "options" in out:
            if _check_ordered_obj(cid, f"{where}.output", out, ["question", "options"], {"question", "options"}):
                if not isinstance(out["options"], list) or not out["options"]:
                    report(cid, f"{where}.output.options 必须是非空数组")
        else:
            _check_ordered_obj(cid, f"{where}.output", out, ["question"], {"question"})
    elif ck == "影响范围判定":
        if not isinstance(out.get("propagate"), bool):
            report(cid, f"{where}.output.propagate 必须是布尔值：{out}")
        elif out["propagate"] is False:
            _check_ordered_obj(cid, f"{where}.output", out, ["propagate", "reason"], {"propagate", "reason"})
        else:
            imp_order = ["propagate", "target_position", "evidence_quotes", "reason"]
            if _check_ordered_obj(cid, f"{where}.output", out, imp_order, set(imp_order)):
                if not isinstance(out["evidence_quotes"], list) or not out["evidence_quotes"]:
                    report(cid, f"{where}.output.evidence_quotes 必须是非空数组")
    else:
        report(cid, f"{where}.call_kind 未实现输出格式核对：{ck!r}")


def _check_stage4_expect_ok(cid, cap, okv):
    if cap in ("src.update_doc", "src.delete_doc"):
        report(cid, f"{cap} 为恒拒绝不可变能力，不应存在 expect.ok")
        return
    if not isinstance(okv, dict):
        report(cid, f"{cap} 的 ok 结果必须是对象：{okv}")
        return

    if cap == "src.register_doc":
        if _check_ordered_obj(cid, "ok", okv, ["doc"], {"doc"}):
            _check_ordered_obj(
                cid, "ok.doc", okv["doc"],
                ["doc", "doc_no", "execution_id", "source", "char_count", "replaces_doc", "content"],
                {"doc", "doc_no", "execution_id", "source", "char_count", "content"},
            )
    elif cap == "src.read_doc":
        if "start" in okv or "end" in okv or "slice_length" in okv:
            _check_ordered_obj(
                cid, "ok", okv,
                ["doc", "position", "source", "char_count", "start", "end", "slice_length", "replaces_doc", "replaced_by", "text"],
                {"doc", "position", "source", "char_count", "start", "end", "slice_length", "text"},
            )
        else:
            _check_ordered_obj(
                cid, "ok", okv,
                ["doc", "position", "source", "char_count", "replaces_doc", "replaced_by", "text"],
                {"doc", "position", "source", "char_count", "text"},
            )
    elif cap == "src.list_docs":
        if _check_ordered_obj(cid, "ok", okv, ["execution_id", "docs"], {"execution_id", "docs"}):
            if not isinstance(okv["docs"], list):
                report(cid, "ok.docs 必须是数组")
            else:
                for d_i, d in enumerate(okv["docs"]):
                    _check_ordered_obj(
                        cid, f"ok.docs[{d_i}]", d,
                        ["doc", "doc_no", "source", "char_count", "replaces_doc", "replaced_by"],
                        {"doc", "doc_no", "source", "char_count"},
                    )
    elif cap == "src.locate_quote":
        _check_ordered_obj(
            cid, "ok", okv,
            ["position", "doc", "start", "end", "quote"],
            {"position", "doc", "start", "end", "quote"},
        )
    elif cap in ("inst.create_root", "inst.create_child", "inst.append_material", "inst.put_field", "inst.complete", "inst.get"):
        if _check_ordered_obj(cid, "ok", okv, ["instance"], {"instance"}):
            _check_instance_snapshot(cid, "ok.instance", okv["instance"])
    elif cap == "inst.void_subtree":
        if _check_ordered_obj(cid, "ok", okv, ["voided_ids", "root_voided"], {"voided_ids", "root_voided"}):
            if not isinstance(okv["voided_ids"], list) or not okv["voided_ids"]:
                report(cid, "ok.voided_ids 必须是非空数组")
            _check_instance_snapshot(cid, "ok.root_voided", okv["root_voided"])
    elif cap == "eval.expression":
        if _check_ordered_obj(cid, "ok", okv, ["result", "passed"], {"result", "passed"}):
            if okv["result"] not in ("成立", "不成立", "不清楚", "因空不成立"):
                report(cid, f"eval.expression 的 result 取值不合法：{okv['result']}")
            if not isinstance(okv["passed"], bool) or okv["passed"] != (okv["result"] == "成立"):
                report(cid, f"eval.expression 的 passed 与 result 不一致：{okv}")
    elif cap == "prob.table_config":
        if list(okv.keys()) == ["entries"]:
            if not isinstance(okv["entries"], list) or len(okv["entries"]) != 14:
                report(cid, "prob.table_config 全表查询 entries 必须为 14 项数组")
            else:
                for e_i, e in enumerate(okv["entries"]):
                    _check_problem_config_snapshot(cid, f"ok.entries[{e_i}]", e)
        elif list(okv.keys()) == ["entry"]:
            _check_problem_config_snapshot(cid, "ok.entry", okv["entry"])
        else:
            report(cid, f"prob.table_config 的 ok 键须为 ['entries'] 或 ['entry']：{list(okv.keys())}")
    elif cap in ("prob.record", "prob.append_step", "prob.get"):
        if _check_ordered_obj(cid, "ok", okv, ["problem"], {"problem"}):
            _check_problem_snapshot(cid, "ok.problem", okv["problem"])
    elif cap == "prob.resolve":
        if _check_ordered_obj(cid, "ok", okv, ["problem", "updated_fields"], {"problem", "updated_fields"}):
            _check_problem_snapshot(cid, "ok.problem", okv["problem"])
            if not isinstance(okv["updated_fields"], list):
                report(cid, "ok.updated_fields 必须是数组")
            else:
                for u_i, uf in enumerate(okv["updated_fields"]):
                    _check_field_state_summary(cid, f"ok.updated_fields[{u_i}]", uf)
    elif cap == "prob.list":
        if _check_ordered_obj(cid, "ok", okv, ["execution_id", "problems"], {"execution_id", "problems"}):
            if not isinstance(okv["problems"], list):
                report(cid, "ok.problems 必须是数组")
            else:
                for p_i, pb in enumerate(okv["problems"]):
                    _check_problem_snapshot(cid, f"ok.problems[{p_i}]", pb)
    elif cap == "ai.validate_script":
        if _check_ordered_obj(cid, "ok", okv, ["format", "step_count", "total_slots", "steps"], {"format", "step_count", "total_slots", "steps"}):
            if okv["format"] != "baton-fake-ai/1" or not isinstance(okv["steps"], list):
                report(cid, f"ai.validate_script 的 ok.format 或 ok.steps 不合规范：{okv}")
            else:
                for s_i, stp in enumerate(okv["steps"]):
                    sw = f"ok.steps[{s_i}]"
                    if not isinstance(stp, dict):
                        report(cid, f"{sw} 必须是对象")
                        continue
                    acts = [ak for ak in ("reply_json", "reply_raw", "throw_error") if ak in stp]
                    if len(acts) != 1:
                        report(cid, f"{sw} 响应动作键须恰好三选一：{list(stp.keys())}")
                        continue
                    act_k = acts[0]
                    exp_s_order = [k for k in ("call_kind", "match", "times", act_k) if k in stp]
                    if (not {"call_kind", "times", act_k} <= set(stp.keys())
                            or not set(stp.keys()) <= {"call_kind", "match", "times", act_k}
                            or list(stp.keys()) != exp_s_order):
                        report(cid, f"{sw} 键或顺序不合规范：{list(stp.keys())}")
                        continue
                    if stp["call_kind"] is None or stp["times"] is None or stp[act_k] is None:
                        report(cid, f"{sw} 属性值不能为 null")
                    if "match" in stp:
                        if not isinstance(stp["match"], dict) or not stp["match"]:
                            report(cid, f"{sw}.match 必须是非空对象")
                        else:
                            _check_ordered_obj(cid, f"{sw}.match", stp["match"], ["field_name", "is_retry", "input_contains"], set())
    elif cap == "ai.call":
        _check_ai_call_result_snapshot(cid, "ok", okv)
    elif cap == "ai.call_sequence":
        if _check_ordered_obj(cid, "ok", okv, ["results"], {"results"}):
            if not isinstance(okv["results"], list) or not okv["results"]:
                report(cid, "ai.call_sequence 的 ok.results 必须是非空数组")
            else:
                for r_i, r_item in enumerate(okv["results"]):
                    _check_ai_call_result_snapshot(cid, f"ok.results[{r_i}]", r_item)


def _check_param_binding_subnode_snapshot(cid, where, sub, allow_plain_str=False):
    if allow_plain_str and isinstance(sub, str):
        return
    if not isinstance(sub, dict):
        report(cid, f"{where} 必须是对象：{sub}")
        return
    payload_keys = [k for k in ("value", "empty", "instance_id", "fields", "items", "ref_target_id") if k in sub]
    if len(payload_keys) != 1:
        report(cid, f"{where} 参数子绑定载荷键不唯一：{list(sub.keys())}")
        return
    pk = payload_keys[0]
    full_order = ["kind", pk] if "kind" in sub else [pk]
    if not _check_ordered_obj(cid, where, sub, full_order, {pk}):
        return
    if pk == "fields":
        if not isinstance(sub["fields"], dict) or not sub["fields"]:
            report(cid, f"{where}.fields 必须是非空对象")
        else:
            for fk, fv in sub["fields"].items():
                _check_param_binding_subnode_snapshot(cid, f"{where}.fields.{fk}", fv, allow_plain_str=False)
    elif pk == "items":
        if not isinstance(sub["items"], list):
            report(cid, f"{where}.items 必须是数组")
        else:
            for it_i, it in enumerate(sub["items"]):
                _check_param_binding_subnode_snapshot(cid, f"{where}.items[{it_i}]", it, allow_plain_str=True)


def _check_param_binding_snapshot(cid, where, pnode):
    if not isinstance(pnode, dict):
        report(cid, f"{where} 必须是对象：{pnode}")
        return
    knd = pnode.get("kind")
    if knd == "ref_list":
        if _check_ordered_obj(cid, where, pnode, ["kind", "item_ids"], {"kind", "item_ids"}):
            if not isinstance(pnode["item_ids"], list):
                report(cid, f"{where}.item_ids 必须是数组")
    elif knd == "value":
        pkeys = [k for k in ("value", "empty", "instance_id", "fields", "items") if k in pnode]
        if len(pkeys) != 1:
            report(cid, f"{where} 按值参数载荷键不唯一：{list(pnode.keys())}")
            return
        pk = pkeys[0]
        if _check_ordered_obj(cid, where, pnode, ["kind", pk], {"kind", pk}):
            _check_param_binding_subnode_snapshot(cid, where, pnode, allow_plain_str=False)
    else:
        report(cid, f"{where}.kind 不合法：{knd!r}")


def _check_deferred_check_snapshot(cid, where, dc):
    if _check_ordered_obj(cid, where, dc, ["at", "scope", "form", "reason"], {"at", "scope", "form", "reason"}):
        if dc["scope"] not in ("本身", "每项", "整体") or dc["form"] not in ("表达式", "自然语言"):
            report(cid, f"{where} 的 scope 或 form 取值不合规范：{dc}")
        if dc["reason"] != "依赖字段尚未确认完结":
            report(cid, f"{where}.reason 必须为 '依赖字段尚未确认完结'：{dc['reason']!r}")


def _check_unassigned_snapshot(cid, where, ua):
    full_order = [
        "instance_id", "seq", "position", "status", "eliminated",
        "eliminated_by_instance_id", "eliminated_by_field", "reported_problem_id",
    ]
    req = {"instance_id", "seq", "position", "status", "eliminated"}
    if not _check_ordered_obj(cid, where, ua, full_order, req):
        return
    st = ua["status"]
    el = ua["eliminated"]
    if not isinstance(el, bool):
        report(cid, f"{where}.eliminated 必须是布尔值")
        return
    if st == "待汇总":
        if el is not False or any(k in ua for k in ("eliminated_by_instance_id", "eliminated_by_field", "reported_problem_id")):
            report(cid, f"{where} 待汇总状态字段组合不合规范：{ua}")
    elif st == "已消去":
        if (el is not True
                or "eliminated_by_instance_id" not in ua
                or "eliminated_by_field" not in ua
                or "reported_problem_id" in ua):
            report(cid, f"{where} 已消去状态字段组合不合规范：{ua}")
    elif st == "已上报":
        if (el is not False
                or "reported_problem_id" not in ua
                or "eliminated_by_instance_id" in ua
                or "eliminated_by_field" in ua):
            report(cid, f"{where} 已上报状态字段组合不合规范：{ua}")
    else:
        report(cid, f"{where}.status 取值不合法：{st!r}")


def _check_annotation_snapshot(cid, where, ann, require_regen=None):
    full_order = [
        "annotation_id", "annotation_no", "execution_id",
        "asking_instance_id", "asking_position", "asking_field",
        "problem_id", "material_doc", "question_text",
        "impact_status", "target_instance_id", "target_position",
        "evidence_positions", "impact_reason",
        "regen_start_instance_id", "new_start_instance_id",
    ]
    req = {
        "annotation_id", "annotation_no", "execution_id",
        "asking_instance_id", "asking_position", "asking_field",
        "problem_id", "material_doc", "question_text", "impact_status",
    }
    if not _check_ordered_obj(cid, where, ann, full_order, req):
        return
    ist = ann["impact_status"]
    if ist not in ("DEFAULT_LOCAL", "NO_PROPAGATE", "PROPAGATED"):
        report(cid, f"{where}.impact_status 取值不合法：{ist!r}")
        return
    is_prop = (ist == "PROPAGATED")
    if (("target_instance_id" in ann) != is_prop
            or ("target_position" in ann) != is_prop
            or ("evidence_positions" in ann) != is_prop):
        report(cid, f"{where} 的 target_*/evidence_positions 条件键与 impact_status={ist!r} 不一致")
    elif is_prop and (not isinstance(ann["evidence_positions"], list) or not ann["evidence_positions"]):
        report(cid, f"{where}.evidence_positions 必须是非空数组")
    if ("impact_reason" in ann) != (ist in ("NO_PROPAGATE", "PROPAGATED")):
        report(cid, f"{where}.impact_reason 条件键与 impact_status={ist!r} 不一致")
    has_r = "regen_start_instance_id" in ann
    has_n = "new_start_instance_id" in ann
    if has_r != has_n:
        report(cid, f"{where} 的 regen_start_instance_id 与 new_start_instance_id 必须同时出现或同时省略")
    elif require_regen is not None and has_r != require_regen:
        report(cid, f"{where} 的 regen_* 出现情况 ({has_r}) 与能力契约 ({require_regen}) 不一致")


def _check_stage5_expect_ok(cid, cap, okv):
    if not isinstance(okv, dict):
        report(cid, f"{cap} 的 ok 结果必须是对象：{okv}")
        return

    if cap in ("run.start_skeleton", "run.resume_skeleton"):
        full_order = ["execution", "root_instance_id", "advanced_fields", "instances", "problems"]
        if _check_ordered_obj(cid, "ok", okv, full_order, set(full_order)):
            _check_link_execution_summary(cid, okv["execution"])
            if not isinstance(okv["advanced_fields"], list):
                report(cid, "ok.advanced_fields 必须是数组")
            else:
                for a_i, af in enumerate(okv["advanced_fields"]):
                    _check_ordered_obj(
                        cid, f"ok.advanced_fields[{a_i}]", af,
                        ["instance_id", "field", "position", "action", "after_status"],
                        {"instance_id", "field", "position", "action", "after_status"},
                    )
            if not isinstance(okv["instances"], list):
                report(cid, "ok.instances 必须是数组")
            else:
                for i_i, inst in enumerate(okv["instances"]):
                    _check_instance_snapshot(cid, f"ok.instances[{i_i}]", inst)
            if not isinstance(okv["problems"], list):
                report(cid, "ok.problems 必须是数组")
            else:
                for p_i, pb in enumerate(okv["problems"]):
                    _check_problem_snapshot(cid, f"ok.problems[{p_i}]", pb)

    elif cap == "run.get_state":
        if _check_ordered_obj(cid, "ok", okv, ["execution", "root_instance_id", "instances", "problems"], {"execution", "instances", "problems"}):
            _check_link_execution_summary(cid, okv["execution"])
            if not isinstance(okv["instances"], list):
                report(cid, "ok.instances 必须是数组")
            else:
                for i_i, inst in enumerate(okv["instances"]):
                    _check_instance_snapshot(cid, f"ok.instances[{i_i}]", inst)
            if not isinstance(okv["problems"], list):
                report(cid, "ok.problems 必须是数组")
            else:
                for p_i, pb in enumerate(okv["problems"]):
                    _check_problem_snapshot(cid, f"ok.problems[{p_i}]", pb)

    elif cap in ("unit.value_field", "unit.ref_field"):
        if _check_ordered_obj(cid, "ok", okv, ["instance", "deferred_checks", "problems"], {"instance", "deferred_checks", "problems"}):
            _check_instance_snapshot(cid, "ok.instance", okv["instance"])
            if not isinstance(okv["deferred_checks"], list):
                report(cid, "ok.deferred_checks 必须是数组")
            else:
                for d_i, dc in enumerate(okv["deferred_checks"]):
                    _check_deferred_check_snapshot(cid, f"ok.deferred_checks[{d_i}]", dc)
            if not isinstance(okv["problems"], list):
                report(cid, "ok.problems 必须是数组")
            else:
                for p_i, pb in enumerate(okv["problems"]):
                    _check_problem_snapshot(cid, f"ok.problems[{p_i}]", pb)

    elif cap == "unit.composite_field":
        full_order = ["instance", "child_instance", "child_args", "deferred_checks", "problems"]
        if _check_ordered_obj(cid, "ok", okv, full_order, {"instance", "deferred_checks", "problems"}):
            _check_instance_snapshot(cid, "ok.instance", okv["instance"])
            if ("child_instance" in okv) != ("child_args" in okv):
                report(cid, "ok.child_instance 与 ok.child_args 必须同时出现或同时省略")
            if "child_instance" in okv:
                _check_instance_snapshot(cid, "ok.child_instance", okv["child_instance"])
            if "child_args" in okv:
                if not isinstance(okv["child_args"], list):
                    report(cid, "ok.child_args 必须是数组")
                else:
                    for ca_i, ca in enumerate(okv["child_args"]):
                        if _check_ordered_obj(
                            cid, f"ok.child_args[{ca_i}]", ca,
                            ["param", "passing_mode", "value"],
                            {"param", "passing_mode", "value"},
                        ):
                            _check_param_binding_snapshot(cid, f"ok.child_args[{ca_i}].value", ca["value"])
            if not isinstance(okv["deferred_checks"], list):
                report(cid, "ok.deferred_checks 必须是数组")
            else:
                for d_i, dc in enumerate(okv["deferred_checks"]):
                    _check_deferred_check_snapshot(cid, f"ok.deferred_checks[{d_i}]", dc)
            if not isinstance(okv["problems"], list):
                report(cid, "ok.problems 必须是数组")
            else:
                for p_i, pb in enumerate(okv["problems"]):
                    _check_problem_snapshot(cid, f"ok.problems[{p_i}]", pb)

    elif cap == "unit.list_field":
        full_order = ["instance", "child_instances", "deferred_checks", "problems"]
        if _check_ordered_obj(cid, "ok", okv, full_order, {"instance", "deferred_checks", "problems"}):
            _check_instance_snapshot(cid, "ok.instance", okv["instance"])
            if "child_instances" in okv:
                if not isinstance(okv["child_instances"], list):
                    report(cid, "ok.child_instances 必须是数组")
                else:
                    for ci_i, ci in enumerate(okv["child_instances"]):
                        _check_instance_snapshot(cid, f"ok.child_instances[{ci_i}]", ci)
            if not isinstance(okv["deferred_checks"], list):
                report(cid, "ok.deferred_checks 必须是数组")
            else:
                for d_i, dc in enumerate(okv["deferred_checks"]):
                    _check_deferred_check_snapshot(cid, f"ok.deferred_checks[{d_i}]", dc)
            if not isinstance(okv["problems"], list):
                report(cid, "ok.problems 必须是数组")
            else:
                for p_i, pb in enumerate(okv["problems"]):
                    _check_problem_snapshot(cid, f"ok.problems[{p_i}]", pb)

    elif cap == "unit.type_check":
        if _check_ordered_obj(cid, "ok", okv, ["instance", "check_results", "problems"], {"instance", "check_results", "problems"}):
            _check_instance_snapshot(cid, "ok.instance", okv["instance"])
            if not isinstance(okv["check_results"], list):
                report(cid, "ok.check_results 必须是数组")
            else:
                cr_order = [
                    "check_index", "at", "form", "status",
                    "eval_result", "problem_id", "retried_fields", "retry_resolved",
                ]
                for c_i, cr in enumerate(okv["check_results"]):
                    cw = f"ok.check_results[{c_i}]"
                    if not _check_ordered_obj(cid, cw, cr, cr_order, {"check_index", "at", "form", "status"}):
                        continue
                    cst = cr["status"]
                    if cst not in ("暂缓", "通过", "重试后通过", "未通过（待引导）"):
                        report(cid, f"{cw}.status 取值不合法：{cst!r}")
                    if ("eval_result" in cr) != (cr["form"] == "表达式" and cst != "暂缓"):
                        report(cid, f"{cw}.eval_result 条件键与 form/status 不一致")
                    if ("problem_id" in cr) != (cst in ("重试后通过", "未通过（待引导）")):
                        report(cid, f"{cw}.problem_id 条件键与 status={cst!r} 不一致")
                    if ("retried_fields" in cr) != ("retry_resolved" in cr):
                        report(cid, f"{cw} 的 retried_fields 与 retry_resolved 必须同时出现或同时省略")
                    if cst == "重试后通过" and (cr.get("retry_resolved") is not True or not cr.get("retried_fields")):
                        report(cid, f"{cw} 在 status=='重试后通过' 时 retry_resolved 须为 true 且 retried_fields 非空")
            if not isinstance(okv["problems"], list):
                report(cid, "ok.problems 必须是数组")
            else:
                for p_i, pb in enumerate(okv["problems"]):
                    _check_problem_snapshot(cid, f"ok.problems[{p_i}]", pb)

    elif cap == "unit.regenerate":
        full_order = [
            "regenerated", "new_target_instance_id", "voided_ids",
            "regenerated_fields", "cache_hit_count", "instances", "problems",
        ]
        req = {"regenerated", "voided_ids", "regenerated_fields", "cache_hit_count", "instances", "problems"}
        if _check_ordered_obj(cid, "ok", okv, full_order, req):
            reg_flag = okv["regenerated"]
            if not isinstance(reg_flag, bool) or ("new_target_instance_id" in okv) != reg_flag:
                report(cid, "ok.regenerated 与 ok.new_target_instance_id 条件键不一致")
            if not isinstance(okv["voided_ids"], list):
                report(cid, "ok.voided_ids 必须是数组")
            if not isinstance(okv["regenerated_fields"], list):
                report(cid, "ok.regenerated_fields 必须是数组")
            else:
                for r_i, rf in enumerate(okv["regenerated_fields"]):
                    if _check_ordered_obj(
                        cid, f"ok.regenerated_fields[{r_i}]", rf,
                        ["instance_id", "field", "position", "reason", "after_status"],
                        {"instance_id", "field", "position", "reason", "after_status"},
                    ):
                        if rf["reason"] not in ("起点换绑", "依赖传播"):
                            report(cid, f"ok.regenerated_fields[{r_i}].reason 取值不合法：{rf['reason']!r}")
            if not isinstance(okv["instances"], list):
                report(cid, "ok.instances 必须是数组")
            else:
                for i_i, inst in enumerate(okv["instances"]):
                    _check_instance_snapshot(cid, f"ok.instances[{i_i}]", inst)
            if not isinstance(okv["problems"], list):
                report(cid, "ok.problems 必须是数组")
            else:
                for p_i, pb in enumerate(okv["problems"]):
                    _check_problem_snapshot(cid, f"ok.problems[{p_i}]", pb)

    elif cap == "unit.render":
        _check_ordered_obj(
            cid, "ok", okv,
            ["instance_id", "position", "type", "rendered"],
            {"instance_id", "position", "type", "rendered"},
        )

    elif cap == "unit.reconstruct":
        full_order = [
            "instance", "status", "rendered_sentence",
            "covered", "omitted", "unassigned", "problems",
        ]
        if _check_ordered_obj(cid, "ok", okv, full_order, {"instance", "status", "unassigned", "problems"}):
            _check_instance_snapshot(cid, "ok.instance", okv["instance"])
            rst = okv["status"]
            if rst not in ("暂缓", "通过", "重试后通过", "未通过（待引导）"):
                report(cid, f"unit.reconstruct 的 ok.status 取值不合法：{rst!r}")
            elif rst == "暂缓":
                if any(k in okv for k in ("rendered_sentence", "covered", "omitted")):
                    report(cid, "unit.reconstruct 在 status=='暂缓' 时不能含 rendered_sentence/covered/omitted")
            else:
                if not all(k in okv for k in ("rendered_sentence", "covered", "omitted")):
                    report(cid, f"unit.reconstruct 在 status=={rst!r} 时必须包含 rendered_sentence/covered/omitted")
                else:
                    if not isinstance(okv["covered"], list) or not isinstance(okv["omitted"], list):
                        report(cid, "ok.covered 与 ok.omitted 必须是数组")
                    else:
                        for c_i, c_it in enumerate(okv["covered"]):
                            if _check_ordered_obj(cid, f"ok.covered[{c_i}]", c_it, ["field", "quote", "position"], {"field"}):
                                if ("quote" in c_it) != ("position" in c_it):
                                    report(cid, f"ok.covered[{c_i}] 的 quote 与 position 必须同时出现或同时省略")
                        for o_i, o_it in enumerate(okv["omitted"]):
                            _check_ordered_obj(
                                cid, f"ok.omitted[{o_i}]", o_it,
                                ["field", "quote", "position", "reason"],
                                {"field", "quote", "position", "reason"},
                            )
            if not isinstance(okv["unassigned"], list):
                report(cid, "ok.unassigned 必须是数组")
            else:
                for u_i, ua in enumerate(okv["unassigned"]):
                    _check_unassigned_snapshot(cid, f"ok.unassigned[{u_i}]", ua)
            if not isinstance(okv["problems"], list):
                report(cid, "ok.problems 必须是数组")
            else:
                for p_i, pb in enumerate(okv["problems"]):
                    _check_problem_snapshot(cid, f"ok.problems[{p_i}]", pb)

    elif cap in ("run.execute", "run.resume"):
        full_order = ["execution", "root_instance_id", "rendered_root", "instances", "problems", "unassigned"]
        if _check_ordered_obj(cid, "ok", okv, full_order, set(full_order)):
            _check_link_execution_summary(cid, okv["execution"])
            if not isinstance(okv["instances"], list):
                report(cid, "ok.instances 必须是数组")
            else:
                for i_i, inst in enumerate(okv["instances"]):
                    _check_instance_snapshot(cid, f"ok.instances[{i_i}]", inst)
            if not isinstance(okv["problems"], list):
                report(cid, "ok.problems 必须是数组")
            else:
                for p_i, pb in enumerate(okv["problems"]):
                    _check_problem_snapshot(cid, f"ok.problems[{p_i}]", pb)
            if not isinstance(okv["unassigned"], list):
                report(cid, "ok.unassigned 必须是数组")
            else:
                for u_i, ua in enumerate(okv["unassigned"]):
                    _check_unassigned_snapshot(cid, f"ok.unassigned[{u_i}]", ua)

    elif cap == "unit.lookup":
        full_order = ["instance", "resolution", "deferred_checks", "problems"]
        if _check_ordered_obj(cid, "ok", okv, full_order, set(full_order)):
            _check_instance_snapshot(cid, "ok.instance", okv["instance"])
            if okv["resolution"] not in ("原文", "用户补充", "原文（回查）", "推断", "待引导"):
                report(cid, f"unit.lookup 的 ok.resolution 取值不合法：{okv['resolution']!r}")
            if not isinstance(okv["deferred_checks"], list):
                report(cid, "ok.deferred_checks 必须是数组")
            else:
                for d_i, dc in enumerate(okv["deferred_checks"]):
                    _check_deferred_check_snapshot(cid, f"ok.deferred_checks[{d_i}]", dc)
            if not isinstance(okv["problems"], list):
                report(cid, "ok.problems 必须是数组")
            else:
                for p_i, pb in enumerate(okv["problems"]):
                    _check_problem_snapshot(cid, f"ok.problems[{p_i}]", pb)

    elif cap == "unit.guide_question":
        full_order = [
            "execution_id", "problem_id", "asking_instance_id", "asking_position",
            "asking_field", "fill_mode", "asked_questions", "question", "options",
        ]
        req = {
            "execution_id", "problem_id", "asking_instance_id", "asking_position",
            "asking_field", "fill_mode", "asked_questions", "question",
        }
        if _check_ordered_obj(cid, "ok", okv, full_order, req):
            fm = okv["fill_mode"]
            if fm not in ("抽取", "选择"):
                report(cid, f"unit.guide_question 的 ok.fill_mode 取值不合法：{fm!r}")
            elif ("options" in okv) != (fm == "选择"):
                report(cid, f"unit.guide_question 的 ok.options 条件键与 fill_mode={fm!r} 不一致")
            elif fm == "选择" and (not isinstance(okv["options"], list) or not okv["options"]):
                report(cid, "unit.guide_question 在选择模式下 ok.options 必须是非空数组")
            if not isinstance(okv["asked_questions"], list):
                report(cid, "unit.guide_question 的 ok.asked_questions 必须是数组")

    elif cap == "unit.impact_scope":
        full_order = ["annotation", "propagate", "regen_start_instance_id", "regen_start_position"]
        if _check_ordered_obj(cid, "ok", okv, full_order, set(full_order)):
            _check_annotation_snapshot(cid, "ok.annotation", okv["annotation"], require_regen=False)
            if not isinstance(okv["propagate"], bool):
                report(cid, "unit.impact_scope 的 ok.propagate 必须是布尔值")

    elif cap in ("run.answer_local", "run.answer_with_impact"):
        full_order = [
            "execution", "annotation", "root_instance_id", "rendered_root",
            "instances", "problems", "unassigned", "annotations",
        ]
        if _check_ordered_obj(cid, "ok", okv, full_order, set(full_order)):
            _check_link_execution_summary(cid, okv["execution"])
            _check_annotation_snapshot(cid, "ok.annotation", okv["annotation"], require_regen=True)
            if not isinstance(okv["instances"], list):
                report(cid, "ok.instances 必须是数组")
            else:
                for i_i, inst in enumerate(okv["instances"]):
                    _check_instance_snapshot(cid, f"ok.instances[{i_i}]", inst)
            if not isinstance(okv["problems"], list):
                report(cid, "ok.problems 必须是数组")
            else:
                for p_i, pb in enumerate(okv["problems"]):
                    _check_problem_snapshot(cid, f"ok.problems[{p_i}]", pb)
            if not isinstance(okv["unassigned"], list):
                report(cid, "ok.unassigned 必须是数组")
            else:
                for u_i, ua in enumerate(okv["unassigned"]):
                    _check_unassigned_snapshot(cid, f"ok.unassigned[{u_i}]", ua)
            if not isinstance(okv["annotations"], list):
                report(cid, "ok.annotations 必须是数组")
            else:
                for a_i, an in enumerate(okv["annotations"]):
                    _check_annotation_snapshot(cid, f"ok.annotations[{a_i}]", an)

    elif cap == "run.mark_missing_temp":
        full_order = [
            "execution", "problem", "missing_fields", "deferred_checks",
            "root_instance_id", "rendered_root",
            "instances", "problems", "unassigned", "annotations",
        ]
        if _check_ordered_obj(cid, "ok", okv, full_order, set(full_order)):
            _check_link_execution_summary(cid, okv["execution"])
            _check_problem_snapshot(cid, "ok.problem", okv["problem"])
            if not isinstance(okv["missing_fields"], list) or not okv["missing_fields"]:
                report(cid, "run.mark_missing_temp 的 ok.missing_fields 必须是非空数组")
            if not isinstance(okv["deferred_checks"], list):
                report(cid, "run.mark_missing_temp 的 ok.deferred_checks 必须是数组")
            if not isinstance(okv["instances"], list):
                report(cid, "ok.instances 必须是数组")
            else:
                for i_i, inst in enumerate(okv["instances"]):
                    _check_instance_snapshot(cid, f"ok.instances[{i_i}]", inst)
            if not isinstance(okv["problems"], list):
                report(cid, "ok.problems 必须是数组")
            else:
                for p_i, pb in enumerate(okv["problems"]):
                    _check_problem_snapshot(cid, f"ok.problems[{p_i}]", pb)
            if not isinstance(okv["unassigned"], list):
                report(cid, "ok.unassigned 必须是数组")
            else:
                for u_i, ua in enumerate(okv["unassigned"]):
                    _check_unassigned_snapshot(cid, f"ok.unassigned[{u_i}]", ua)
            if not isinstance(okv["annotations"], list):
                report(cid, "ok.annotations 必须是数组")
            else:
                for a_i, an in enumerate(okv["annotations"]):
                    _check_annotation_snapshot(cid, f"ok.annotations[{a_i}]", an)

    elif cap == "run.confirm_missing_temp":
        full_order = [
            "execution", "decision", "confirmed_missing_fields", "confirmed_deferred_checks",
            "root_instance_id", "rendered_root",
            "instances", "problems", "unassigned", "annotations",
        ]
        if _check_ordered_obj(cid, "ok", okv, full_order, set(full_order)):
            _check_link_execution_summary(cid, okv["execution"])
            if okv["decision"] not in ("确认完成", "放弃"):
                report(cid, f"run.confirm_missing_temp 的 ok.decision 取值不合法：{okv['decision']!r}")
            if not isinstance(okv["confirmed_missing_fields"], list) or not okv["confirmed_missing_fields"]:
                report(cid, "run.confirm_missing_temp 的 ok.confirmed_missing_fields 必须是非空数组")
            if not isinstance(okv["confirmed_deferred_checks"], list):
                report(cid, "run.confirm_missing_temp 的 ok.confirmed_deferred_checks 必须是数组")
            if not isinstance(okv["instances"], list):
                report(cid, "ok.instances 必须是数组")
            else:
                for i_i, inst in enumerate(okv["instances"]):
                    _check_instance_snapshot(cid, f"ok.instances[{i_i}]", inst)
            if not isinstance(okv["problems"], list):
                report(cid, "ok.problems 必须是数组")
            else:
                for p_i, pb in enumerate(okv["problems"]):
                    _check_problem_snapshot(cid, f"ok.problems[{p_i}]", pb)
            if not isinstance(okv["unassigned"], list):
                report(cid, "ok.unassigned 必须是数组")
            else:
                for u_i, ua in enumerate(okv["unassigned"]):
                    _check_unassigned_snapshot(cid, f"ok.unassigned[{u_i}]", ua)
            if not isinstance(okv["annotations"], list):
                report(cid, "ok.annotations 必须是数组")
            else:
                for a_i, an in enumerate(okv["annotations"]):
                    _check_annotation_snapshot(cid, f"ok.annotations[{a_i}]", an)
    else:
        report(cid, f"未实现 expect.ok 格式核对的能力：{cap!r}")


def check_group(g):
    name = g.get("group", "?")
    if list(g.keys()) != TOP_KEYS:
        report(name, f"外层的键或顺序不对：{list(g.keys())}")
    if g.get("format") != "baton-cases/1":
        report(name, "format 必须是 baton-cases/1")
    cells = OrderedDict()
    for row in g["matrix"]:
        for c in row["cells"]:
            key = f"{row['row']}/{c}"
            if key in cells:
                report(name, f"矩阵格子重复：{key}")
            cells[key] = []
    for i, case in enumerate(g["cases"], 1):
        cid = case.get("id")
        if cid != f"{name}-{i:03d}":
            report(name, f"第 {i} 个用例的编号应为 {name}-{i:03d}，实际为 {cid}")
        if list(case.keys()) != CASE_KEYS:
            report(cid, f"用例的键或顺序不对：{list(case.keys())}")
        cap = case.get("capability")
        if cap not in CAPABILITIES:
            report(cid, f"未登记的能力：{cap}")
        exp = case.get("expect", {})
        if list(exp.keys()) not in (["ok"], ["error"]):
            report(cid, "expect 只能有 ok 或 error 之一")
        elif "error" in exp and cap in CAPABILITIES and exp["error"] not in CAPABILITIES[cap]:
            report(cid, f"错误码 {exp['error']} 不属于能力 {cap}")
        elif cap == "check.design" and "ok" in exp:
            errs = exp["ok"].get("errors")
            if list(exp["ok"].keys()) != ["errors"] or not isinstance(errs, list):
                report(cid, "静态检查的 ok 只有 errors 一项")
            else:
                _check_error_list(cid, errs)
        elif cap in ("library.finalize", "library.preview") and "ok" in exp:
            okv = exp["ok"]
            if okv.get("finalized") is False:
                _check_error_list(cid, okv.get("errors"))
            elif okv.get("finalized") is True:
                for item in okv.get("cascade", []):
                    if item.get("result") == "检查不通过":
                        _check_error_list(cid, item.get("errors"))
        elif cap == "library.import_preview" and "ok" in exp:
            okv = exp["ok"]
            if okv.get("valid") is False:
                if list(okv.keys()) != ["valid", "errors"]:
                    report(cid, f"import_preview 未通过时 ok 的键须为 ['valid', 'errors']：{list(okv.keys())}")
                else:
                    _check_error_list(cid, okv.get("errors"))
            elif okv.get("valid") is not True:
                report(cid, f"import_preview 的 valid 必须是布尔值：{okv}")
        elif cap == "library.import" and "ok" in exp:
            if exp["ok"].get("valid") is not True:
                report(cid, f"library.import 的 ok 结果 valid 必须为 true：{exp['ok']}")
        elif isinstance(cap, str) and cap.startswith("link.") and "ok" in exp:
            rlink = __import__("reference_link")
            okv = exp["ok"]
            if not isinstance(okv, dict):
                report(cid, f"{cap} 的 ok 结果必须是对象：{okv}")
            elif cap == "link.allocate_id":
                if list(okv.keys()) != ["ids"] or not isinstance(okv["ids"], list) or not okv["ids"]:
                    report(cid, f"link.allocate_id 的 ok 须为非空 ids 数组：{okv}")
            elif cap in ("link.create_execution", "link.get_execution", "link.void_execution"):
                if list(okv.keys()) != ["execution"]:
                    report(cid, f"{cap} 的 ok 键须为 ['execution']：{list(okv.keys())}")
                else:
                    _check_link_execution_summary(cid, okv["execution"])
            elif cap == "link.check":
                if okv.get("linked") is False:
                    if list(okv.keys()) != ["linked", "outcome", "problems"] or okv.get("outcome") != "执行未开始":
                        report(cid, f"link.check 未通过时 ok 键序或 outcome 不对：{okv}")
                    else:
                        _check_link_problems(cid, okv["problems"])
                elif okv.get("linked") is True:
                    if list(okv.keys()) != ["linked", "entry_type", "dependencies"] or not isinstance(okv["dependencies"], list):
                        report(cid, f"link.check 通过时 ok 键序不对：{okv}")
                    else:
                        dep_ids = []
                        for d in okv["dependencies"]:
                            if not isinstance(d, dict) or list(d.keys()) != ["type", "identifier", "version", "name", "deprecated"]:
                                report(cid, f"link.check 的 dependencies 元素键序不对：{d}")
                                break
                            dep_ids.append(d["identifier"])
                        else:
                            if not dep_ids or dep_ids != sorted(dep_ids) or len(dep_ids) != len(set(dep_ids)):
                                report(cid, f"link.check 的 dependencies 须非空并按 identifier 严格升序去重：{dep_ids}")
                else:
                    report(cid, f"link.check 的 linked 必须是布尔值：{okv}")
            elif cap == "link.prepare_execution":
                if okv.get("linked") is False:
                    if list(okv.keys()) != ["linked", "outcome", "problems"] or okv.get("outcome") != "执行未开始":
                        report(cid, f"link.prepare_execution 未通过时 ok 键序或 outcome 不对：{okv}")
                    else:
                        _check_link_problems(cid, okv["problems"])
                elif okv.get("linked") is True:
                    if list(okv.keys()) != ["linked", "execution", "plan"]:
                        report(cid, f"link.prepare_execution 通过时 ok 键序须为 ['linked', 'execution', 'plan']：{list(okv.keys())}")
                    else:
                        _check_link_execution_summary(cid, okv["execution"])
                        try:
                            rlink.validate_plan_snapshot(okv["plan"], strict_key_order=True)
                        except rlink.CaseStateError as err:
                            report(cid, f"expect.ok.plan 结构或键序不合规范：{err}")
                else:
                    report(cid, f"link.prepare_execution 的 linked 必须是布尔值：{okv}")
            elif cap == "link.get_plan":
                if list(okv.keys()) != ["execution", "plan"]:
                    report(cid, f"link.get_plan 的 ok 键序须为 ['execution', 'plan']：{list(okv.keys())}")
                else:
                    _check_link_execution_summary(cid, okv["execution"])
                    try:
                        rlink.validate_plan_snapshot(okv["plan"], strict_key_order=True)
                    except rlink.CaseStateError as err:
                        report(cid, f"expect.ok.plan 结构或键序不合规范：{err}")
        elif isinstance(cap, str) and cap.split(".")[0] in STAGE4_LAYERS and "ok" in exp:
            _check_stage4_expect_ok(cid, cap, exp["ok"])
        elif isinstance(cap, str) and cap.split(".")[0] in STAGE5_LAYERS and "ok" in exp:
            _check_stage5_expect_ok(cid, cap, exp["ok"])
        if isinstance(cap, str) and cap.split(".")[0] in ({"link"} | STAGE4_LAYERS | STAGE5_LAYERS) and isinstance(case.get("input"), dict):
            st = case["input"].get("state")
            if isinstance(st, dict) and isinstance(st.get("executions"), list):
                rlink = __import__("reference_link")
                for eidx, ex in enumerate(st["executions"]):
                    if isinstance(ex, dict) and "plan" in ex:
                        try:
                            rlink.validate_plan_snapshot(ex["plan"], strict_key_order=True)
                        except rlink.CaseStateError as err:
                            report(cid, f"state.executions[{eidx}].plan 结构或键序不合规范：{err}")
        if not case.get("covers"):
            report(cid, "没有写覆盖哪个格子")
        for cov in case.get("covers", []):
            if cov not in cells:
                report(cid, f"覆盖的格子不在矩阵里：{cov}")
            else:
                cells[cov].append(cid)
    for key, ids in cells.items():
        if not ids:
            report(name, f"矩阵空格：{key}")
    return cells


def render_coverage(groups, all_cells):
    lines = ["# 覆盖矩阵", "",
             "> 由 `docs/tests/tools/casecheck.py --write` 根据用例文件生成，不要手改。",
             "> 行是规范条目，格子是第五节要求的各种情况；每个格子列出覆盖它的用例编号。", ""]
    total_cells = total_cases = 0
    for g in groups:
        cells = all_cells[g["group"]]
        total_cells += len(cells)
        total_cases += len(g["cases"])
        lines += [f"## {g['group']} {g['title']}", "",
                  f"用例 {len(g['cases'])} 个，格子 {len(cells)} 个，空格 {sum(1 for v in cells.values() if not v)} 个。", ""]
        for row in g["matrix"]:
            lines += [f"### {row['row']} {row['title']}（{row['spec']}）", "", "| 情况 | 用例 |", "|---|---|"]
            for c in row["cells"]:
                ids = cells[f"{row['row']}/{c}"]
                short = "、".join(i.rsplit("-", 1)[1] for i in ids) or "**空**"
                lines.append(f"| {c} | {short} |")
            lines.append("")
    lines.insert(4, f"共 {len(groups)} 组、{total_cases} 个用例、{total_cells} 个格子。")
    lines.insert(5, "")
    return "\n".join(lines)


def run_reference(groups, samples_dir):
    import copy
    import reference_lex
    import reference_syntax
    import reference_model
    import reference_check
    import reference_db
    import reference_library
    import reference_link
    import reference_src
    import reference_inst
    import reference_eval
    import reference_prob
    import reference_ai
    import reference_unit
    import reference_run
    reference_model.SAMPLES_DIR = samples_dir
    impls = {
        "lex": reference_lex,
        "syntax": reference_syntax,
        "model": reference_model,
        "check": reference_check,
        "db": reference_db,
        "library": reference_library,
        "link": reference_link,
        "src": reference_src,
        "inst": reference_inst,
        "eval": reference_eval,
        "prob": reference_prob,
        "ai": reference_ai,
        "unit": reference_unit,
        "run": reference_run,
    }
    by_id = {c["id"]: c for g in groups for c in g["cases"]}
    failed = 0
    for g in groups:
        for case in g["cases"]:
            cap = case["capability"]
            layer = cap.split(".")[0]
            before = after = None
            is_stage4_stateful = (layer in STAGE4_LAYERS and cap not in STAGE4_STATELESS_CAPS)
            is_stage5_stateful = (layer in STAGE5_LAYERS)
            if layer == "library":
                try:
                    got, before, after = reference_library.execute_with_state(cap, case["input"])
                except reference_library.CaseStateError as err:
                    report(case["id"], f"用例写法错误：{err}")
                    failed += 1
                    continue
            elif layer == "link":
                try:
                    got, before, after = reference_link.execute_with_state(cap, case["input"])
                except reference_link.CaseStateError as err:
                    report(case["id"], f"用例写法错误：{err}")
                    failed += 1
                    continue
            elif is_stage4_stateful or is_stage5_stateful:
                try:
                    got, before, after = impls[layer].execute_with_state(cap, case["input"])
                except impls[layer].CaseStateError as err:
                    report(case["id"], f"用例写法错误：{err}")
                    failed += 1
                    continue
            else:
                got = impls[layer].run(cap, case["input"])
            exp = case["expect"]
            if cap in ("model.roundtrip", "db.roundtrip") and "ok" in exp and "ok" in got:
                src = case if exp["ok"]["text_of"] == "input" else by_id[exp["ok"]["text_of"]]
                input_fn = reference_model.input_text if cap == "model.roundtrip" else reference_db.input_text
                same = got["ok"]["text"] == input_fn(src["input"])
            else:
                same = got == exp
            if same and "ok" in exp and cap in reference_syntax.GENERATORS:
                same = reference_syntax.GENERATORS[cap](got["ok"]) == case["input"]
                if not same:
                    report(case["id"], "往返不成立：由结果重新生成的文本与输入不同")
                    failed += 1
                    continue
            if same and layer == "library":
                msg = reference_library.verify_post_state(cap, case["input"], got, before, after)
                if msg is not None:
                    report(case["id"], f"执行后类型库状态与返回结果不一致：{msg}")
                    failed += 1
                    continue
            if same and layer == "link":
                msg = reference_link.verify_post_state(cap, case["input"], got, before, after)
                if msg is not None:
                    report(case["id"], f"执行后运行状态与返回结果不一致：{msg}")
                    failed += 1
                    continue
            if same and (is_stage4_stateful or is_stage5_stateful):
                msg = impls[layer].verify_post_state(cap, case["input"], got, before, after)
                if msg is not None:
                    report(case["id"], f"执行后运行状态与返回结果不一致：{msg}")
                    failed += 1
                    continue
            if same and cap == "src.locate_quote" and "ok" in exp:
                read_inp = {
                    "execution_id": case["input"]["execution_id"],
                    "position": got["ok"]["position"],
                }
                if "state" in case["input"]:
                    read_inp["state"] = copy.deepcopy(case["input"]["state"])
                read_res, _, _ = reference_src.execute_with_state("src.read_doc", read_inp)
                if "ok" not in read_res or read_res["ok"].get("text") != case["input"]["quote"]:
                    report(case["id"], f"locate_quote 定位结果经 read_doc 读回切片与输入 quote 不一致：{read_res}")
                    failed += 1
                    continue
            if not same:
                failed += 1
                shown = (got if cap not in ("model.roundtrip", "db.roundtrip") or "error" in got
                         else {"ok": "（写出的文本与期望不同）"})
                report(case["id"], f"参考实现结果与期望不一致：期望 {json.dumps(exp, ensure_ascii=False)}，"
                                   f"参考实现 {json.dumps(shown, ensure_ascii=False)}")
    return failed


def check_samples(samples_dir):
    """交换格式样例中的全部表达式、定义句、传参的值，都必须能解析，并且往返不变。"""
    import reference_syntax as S
    n = 0
    for name in ("builtin.json", "samples.json", "goal.json"):
        with open(os.path.join(samples_dir, name), encoding="utf-8") as fh:
            pkg = json.load(fh)
        for t in pkg["types"]:
            items = [("syntax.template", t["sentence"])]
            items += [("syntax.expression", c["content"]) for c in t.get("type_checks", []) if c["form"] == "表达式"]
            for f in t["fields"]:
                items += [("syntax.expression", c["content"]) for c in f.get("field_checks", [])
                          if c["form"] == "表达式"]
                items += [("syntax.arg_value", a["value"]) for a in f.get("arguments", [])]
            for cap, text in items:
                n += 1
                r = S.run(cap, text)
                if "error" in r or S.GENERATORS[cap](r["ok"]) != text:
                    report(f"{name}:{t['identifier']}", f"{cap} 解析或往返失败：{text}")
    return n


def check_sample_plans(samples_dir):
    """将 samples.json（12 个类型）与 goal.json（6 个类型）依次导入定稿后，对全部 18 个 @1 类型核对链接与执行计划。"""
    import copy
    import reference_library as LIB
    import reference_link as RL
    import reference_model as M
    M.SAMPLES_DIR = samples_dir
    lib = LIB.Library()
    for name in ("samples.json", "goal.json"):
        with open(os.path.join(samples_dir, name), encoding="utf-8") as fh:
            pkg = json.load(fh, object_pairs_hook=OrderedDict)
        prev = lib.import_preview({"package": pkg})
        if "ok" not in prev or prev["ok"].get("valid") is not True:
            report(name, f"样例包导入预览失败：{prev}")
            return 0
        imp = lib.import_confirm({"package": pkg, "preview": prev["ok"]})
        if "ok" not in imp or imp["ok"].get("valid") is not True:
            report(name, f"样例包导入确认失败：{imp}")
            return 0
        fin = lib.finalize({"design": pkg["design"]["name"]})
        if "ok" not in fin or fin["ok"].get("finalized") is not True:
            report(name, f"样例包定稿失败：{fin}")
            return 0

    lib_snap = lib.export_state()
    base_state = {
        "finalized": copy.deepcopy(lib_snap["finalized"]),
        "designs": copy.deepcopy(lib_snap["designs"]),
    }
    checked = 0
    for entry in sorted(lib_snap["finalized"], key=lambda e: (e["identifier"], e["version"])):
        entry_type = f"{entry['identifier']}@{entry['version']}"
        chk_inp = {"state": copy.deepcopy(base_state), "entry_type": entry_type}
        chk_res, chk_before, chk_after = RL.execute_with_state("link.check", chk_inp)
        if "ok" not in chk_res or chk_res["ok"].get("linked") is not True:
            report(entry_type, f"样例 link.check 未通过：{chk_res}")
            continue
        chk_msg = RL.verify_post_state("link.check", chk_inp, chk_res, chk_before, chk_after)
        if chk_msg is not None:
            report(entry_type, f"样例 link.check 后状态不一致：{chk_msg}")
            continue

        prep_inp = {"state": copy.deepcopy(base_state), "stage": "sample_stage", "entry_type": entry_type}
        prep_res, prep_before, prep_after = RL.execute_with_state("link.prepare_execution", prep_inp)
        if "ok" not in prep_res or prep_res["ok"].get("linked") is not True:
            report(entry_type, f"样例 link.prepare_execution 未通过：{prep_res}")
            continue
        try:
            canon_plan = RL.validate_plan_snapshot(prep_res["ok"]["plan"], strict_key_order=True)
        except RL.CaseStateError as err:
            report(entry_type, f"样例 baton-plan/1 结构或键序校验失败：{err}")
            continue
        if canon_plan != prep_res["ok"]["plan"]:
            report(entry_type, "样例 baton-plan/1 规范化前后不一致")
            continue
        if prep_res["ok"]["plan"]["static_types"] != chk_res["ok"]["dependencies"]:
            report(entry_type, "样例 plan.static_types 与 link.check.dependencies 不一致")
            continue
        prep_msg = RL.verify_post_state("link.prepare_execution", prep_inp, prep_res, prep_before, prep_after)
        if prep_msg is not None:
            report(entry_type, f"样例 link.prepare_execution 后状态不一致：{prep_msg}")
            continue

        saved_state = {
            "finalized": prep_after["library"]["finalized"],
            "designs": prep_after["library"]["designs"],
            "allocated_ids": prep_after["allocated_ids"],
            "executions": prep_after["executions"],
        }
        get_inp = {"state": saved_state, "execution_id": prep_res["ok"]["execution"]["execution_id"]}
        get_res, get_before, get_after = RL.execute_with_state("link.get_plan", get_inp)
        if ("ok" not in get_res
                or get_res["ok"]["execution"] != prep_res["ok"]["execution"]
                or get_res["ok"]["plan"] != prep_res["ok"]["plan"]):
            report(entry_type, f"样例 link.get_plan 读回与写入快照不一致：{get_res}")
            continue
        get_msg = RL.verify_post_state("link.get_plan", get_inp, get_res, get_before, get_after)
        if get_msg is not None:
            report(entry_type, f"样例 link.get_plan 后状态不一致：{get_msg}")
            continue
        checked += 1
    if checked != 18:
        report("samples", f"已定稿样例类型数量应为 18，实际通过 {checked}")
    return checked


def main():
    args = sys.argv[1:]
    case_dir = args[0]
    cov_path = args[args.index("--coverage") + 1]
    groups = load_groups(case_dir)
    all_cells = {g["group"]: check_group(g) for g in groups}
    text = render_coverage(groups, all_cells) + "\n"
    if "--write" in args:
        with open(cov_path, "w", encoding="utf-8", newline="\n") as fh:
            fh.write(text)
    elif not os.path.exists(cov_path) or open(cov_path, encoding="utf-8").read() != text:
        report("coverage.md", "与用例文件不一致，请用 --write 重新生成")
    n_cases = sum(len(g["cases"]) for g in groups)
    n_cells = sum(len(c) for c in all_cells.values())
    print(f"用例组 {len(groups)} 个，用例 {n_cases} 个，矩阵格子 {n_cells} 个")
    if "--reference" in args:
        samples_dir = args[args.index("--samples") + 1]
        failed = run_reference(groups, samples_dir)
        print(f"参考实现：{n_cases - failed} 个与期望一致，{failed} 个不一致")
        print(f"交换格式样例：{check_samples(samples_dir)} 处表达式、定义句、传参的值全部核对")
        print(f"样例链接与执行计划：{check_sample_plans(samples_dir)} 个已定稿类型全部核对")
    if problems:
        print("\n".join(problems))
        sys.exit(1)
    print("全部通过")


if __name__ == "__main__":
    main()
