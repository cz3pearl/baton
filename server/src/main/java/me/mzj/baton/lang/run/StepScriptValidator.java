package me.mzj.baton.lang.run;

import com.fasterxml.jackson.databind.JsonNode;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.lex.InstancePosition;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.run.StepScript.StepAction;
import me.mzj.baton.lang.run.StepScript.StepMatch;
import me.mzj.baton.lang.run.StepScript.StepProblemKind;
import me.mzj.baton.lang.run.StepScript.StepSlot;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code baton-step-script/1} 第 2 层静态结构、键白名单、词法与载荷校验器
 *（严格对齐 {@code reference_run.py#validate_step_script_obj}，任何违规统一抛 {@link RunErrorCode#STEP_SCRIPT_INVALID}）。
 */
public final class StepScriptValidator {

    private static final Set<String> MATCH_ALLOWED_KEYS = Set.of("field", "type", "instance_position");
    private static final Set<String> CONFIRM_LITERAL_KEYS = Set.of("match", "times", "action", "value", "materials");
    private static final Set<String> CONFIRM_EMPTY_KEYS = Set.of("match", "times", "action");
    private static final Set<String> CONFIRM_REF_KEYS = Set.of(
            "match", "times", "action", "target_index", "target_indices", "materials"
    );
    private static final Set<String> CONFIRM_COMPOSITE_KEYS = Set.of(
            "match", "times", "action", "materials", "item_materials"
    );
    private static final Set<String> FAIL_PROBLEM_KEYS = Set.of(
            "match", "times", "action", "problem_kind", "reason"
    );

    private StepScriptValidator() {
    }

    public static StepScript validate(JsonNode rawScript) {
        if (rawScript == null || !rawScript.isObject() || rawScript.isEmpty()) {
            throw invalid("step_script 必须是非空 JSON 对象");
        }
        for (Map.Entry<String, JsonNode> entry : rawScript.properties()) {
            if (entry.getValue() == null || entry.getValue().isNull()) {
                throw invalid("step_script 顶层属性值不能为 null: " + entry.getKey());
            }
        }
        if (rawScript.size() != 2 || !rawScript.has("format") || !rawScript.has("steps")) {
            throw invalid("step_script 顶层键集合必须精确为 {format, steps}");
        }
        JsonNode formatNode = rawScript.get("format");
        if (!formatNode.isTextual() || !StepScript.FORMAT_VERSION.equals(formatNode.textValue())) {
            throw invalid("step_script.format 必须为 " + StepScript.FORMAT_VERSION);
        }
        JsonNode stepsNode = rawScript.get("steps");
        if (!stepsNode.isArray()) {
            throw invalid("step_script.steps 必须是数组");
        }

        List<StepSlot> slots = new ArrayList<>(stepsNode.size());
        for (int i = 0; i < stepsNode.size(); i++) {
            slots.add(validateStepSlot(stepsNode.get(i), i));
        }
        return new StepScript(slots);
    }

    private static StepSlot validateStepSlot(JsonNode stp, int idx) {
        if (stp == null || !stp.isObject() || stp.isEmpty()) {
            throw invalid("steps[" + idx + "] 必须是非空 JSON 对象");
        }
        requireNoNullOrEmptyContainerValues(stp, "steps[" + idx + "]");
        if (!stp.has("match") || !stp.has("action")) {
            throw invalid("steps[" + idx + "] 必须包含 match 与 action");
        }

        StepMatch match = validateMatch(stp.get("match"), idx);

        int times = 1;
        if (stp.has("times")) {
            JsonNode tNode = stp.get("times");
            if (!tNode.isIntegralNumber() || !tNode.canConvertToInt()) {
                throw invalid("steps[" + idx + "].times 必须为整数");
            }
            int tVal = tNode.intValue();
            if (tVal < 1 || tVal > StepScript.MAX_SLOT_TIMES) {
                throw invalid("steps[" + idx + "].times 必须在 1.." + StepScript.MAX_SLOT_TIMES + " 之间: " + tVal);
            }
            times = tVal;
        }

        JsonNode actNode = stp.get("action");
        if (!actNode.isTextual()) {
            throw invalid("steps[" + idx + "].action 必须为字符串");
        }
        StepAction action = StepAction.tryFromWireName(actNode.textValue())
                .orElseThrow(() -> invalid("steps[" + idx + "].action 不在允许动作白名单中: " + actNode.textValue()));

        return switch (action) {
            case CONFIRM_LITERAL -> validateConfirmLiteral(stp, idx, match, times);
            case CONFIRM_EMPTY -> validateConfirmEmpty(stp, idx, match, times);
            case CONFIRM_REF -> validateConfirmRef(stp, idx, match, times);
            case CONFIRM_COMPOSITE -> validateConfirmComposite(stp, idx, match, times);
            case FAIL_PROBLEM -> validateFailProblem(stp, idx, match, times);
        };
    }

    private static StepMatch validateMatch(JsonNode mRaw, int idx) {
        if (mRaw == null || !mRaw.isObject() || mRaw.isEmpty()) {
            throw invalid("steps[" + idx + "].match 必须是非空 JSON 对象");
        }
        requireNoNullOrEmptyContainerValues(mRaw, "steps[" + idx + "].match");
        requireKeysSubsetOf(mRaw, MATCH_ALLOWED_KEYS, "steps[" + idx + "].match");
        if (!mRaw.has("field")) {
            throw invalid("steps[" + idx + "].match 缺少必填键 field");
        }
        JsonNode fieldNode = mRaw.get("field");
        if (!fieldNode.isTextual() || !LexChars.isIdentifier(fieldNode.textValue())) {
            throw invalid("steps[" + idx + "].match.field 标识符词法不合法");
        }
        String field = fieldNode.textValue();

        String type = null;
        if (mRaw.has("type")) {
            JsonNode tyNode = mRaw.get("type");
            if (!tyNode.isTextual()) {
                throw invalid("steps[" + idx + "].match.type 必须为字符串");
            }
            String mTy = tyNode.textValue();
            if (!InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(mTy)) {
                TypeRef parsed;
                try {
                    parsed = TypeRef.parse(mTy);
                } catch (LexException ex) {
                    throw invalid("steps[" + idx + "].match.type 类型名词法不合法: " + mTy);
                }
                if (!(parsed instanceof StaticTypeRef sr) || sr.version() == null) {
                    throw invalid("steps[" + idx + "].match.type 必须为带版本静态类型或 R6 内置复合类型: " + mTy);
                }
            }
            type = mTy;
        }

        String instancePosition = null;
        if (mRaw.has("instance_position")) {
            JsonNode posNode = mRaw.get("instance_position");
            if (!posNode.isTextual()) {
                throw invalid("steps[" + idx + "].match.instance_position 必须为字符串");
            }
            String mIpos = posNode.textValue();
            try {
                InstancePosition.parse(mIpos);
            } catch (LexException ex) {
                throw invalid("steps[" + idx + "].match.instance_position 实例位置词法不合法: " + mIpos);
            }
            instancePosition = mIpos;
        }

        return new StepMatch(field, type, instancePosition);
    }

    private static StepSlot validateConfirmLiteral(JsonNode stp, int idx, StepMatch match, int times) {
        requireKeysSubsetOf(stp, CONFIRM_LITERAL_KEYS, "steps[" + idx + "]");
        if (!stp.has("value")) {
            throw invalid("steps[" + idx + "] confirm_literal 缺少必填键 value");
        }
        JsonNode valNode = stp.get("value");
        boolean isList;
        String scalarVal = null;
        List<String> listVals = null;
        if (valNode.isTextual()) {
            String s = valNode.textValue();
            if (s.isEmpty() || s.indexOf('\0') >= 0) {
                throw invalid("steps[" + idx + "].value 字符串不能为空或包含 NUL 字符");
            }
            isList = false;
            scalarVal = s;
        } else if (valNode.isArray() && !valNode.isEmpty()) {
            List<String> vals = new ArrayList<>(valNode.size());
            for (int j = 0; j < valNode.size(); j++) {
                JsonNode elem = valNode.get(j);
                if (!elem.isTextual()) {
                    throw invalid("steps[" + idx + "].value[" + j + "] 必须为字符串");
                }
                String s = elem.textValue();
                if (s.isEmpty() || s.indexOf('\0') >= 0) {
                    throw invalid("steps[" + idx + "].value[" + j + "] 不能为空或包含 NUL 字符");
                }
                vals.add(s);
            }
            isList = true;
            listVals = vals;
        } else {
            throw invalid("steps[" + idx + "].value 必须是非空字符串或非空字符串数组");
        }

        List<String> materials = stp.has("materials")
                ? validateNonEmptyMatPosList(stp.get("materials"), "steps[" + idx + "].materials")
                : null;

        return new StepSlot(
                match,
                times,
                StepAction.CONFIRM_LITERAL,
                isList,
                scalarVal,
                listVals,
                null,
                null,
                materials,
                null,
                null,
                null
        );
    }

    private static StepSlot validateConfirmEmpty(JsonNode stp, int idx, StepMatch match, int times) {
        requireKeysSubsetOf(stp, CONFIRM_EMPTY_KEYS, "steps[" + idx + "]");
        return new StepSlot(
                match,
                times,
                StepAction.CONFIRM_EMPTY,
                false,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null
        );
    }

    private static StepSlot validateConfirmRef(JsonNode stp, int idx, StepMatch match, int times) {
        requireKeysSubsetOf(stp, CONFIRM_REF_KEYS, "steps[" + idx + "]");
        boolean hasSingle = stp.has("target_index");
        boolean hasMulti = stp.has("target_indices");
        if (hasSingle == hasMulti) {
            throw invalid("steps[" + idx + "] confirm_ref 的 target_index 与 target_indices 必须严格二选一");
        }
        Integer targetIndex = null;
        List<Integer> targetIndices = null;
        if (hasSingle) {
            targetIndex = requirePositiveInt(stp.get("target_index"), "steps[" + idx + "].target_index");
        } else {
            JsonNode tisNode = stp.get("target_indices");
            if (!tisNode.isArray() || tisNode.isEmpty()) {
                throw invalid("steps[" + idx + "].target_indices 必须是非空正整数数组");
            }
            List<Integer> tis = new ArrayList<>(tisNode.size());
            for (int j = 0; j < tisNode.size(); j++) {
                tis.add(requirePositiveInt(tisNode.get(j), "steps[" + idx + "].target_indices[" + j + "]"));
            }
            targetIndices = tis;
        }

        List<String> materials = stp.has("materials")
                ? validateNonEmptyMatPosList(stp.get("materials"), "steps[" + idx + "].materials")
                : null;

        return new StepSlot(
                match,
                times,
                StepAction.CONFIRM_REF,
                false,
                null,
                null,
                targetIndex,
                targetIndices,
                materials,
                null,
                null,
                null
        );
    }

    private static StepSlot validateConfirmComposite(JsonNode stp, int idx, StepMatch match, int times) {
        requireKeysSubsetOf(stp, CONFIRM_COMPOSITE_KEYS, "steps[" + idx + "]");
        if (stp.has("materials") && stp.has("item_materials")) {
            throw invalid("steps[" + idx + "] confirm_composite 的 materials 与 item_materials 互斥");
        }
        List<String> materials = stp.has("materials")
                ? validateNonEmptyMatPosList(stp.get("materials"), "steps[" + idx + "].materials")
                : null;

        List<List<String>> itemMaterials = null;
        if (stp.has("item_materials")) {
            JsonNode imRaw = stp.get("item_materials");
            if (!imRaw.isArray() || imRaw.isEmpty()) {
                throw invalid("steps[" + idx + "].item_materials 必须是非空二维素材位置数组");
            }
            List<List<String>> outer = new ArrayList<>(imRaw.size());
            for (int j = 0; j < imRaw.size(); j++) {
                outer.add(validateNonEmptyMatPosList(
                        imRaw.get(j),
                        "steps[" + idx + "].item_materials[" + j + "]"
                ));
            }
            itemMaterials = outer;
        }

        return new StepSlot(
                match,
                times,
                StepAction.CONFIRM_COMPOSITE,
                false,
                null,
                null,
                null,
                null,
                materials,
                itemMaterials,
                null,
                null
        );
    }

    private static StepSlot validateFailProblem(JsonNode stp, int idx, StepMatch match, int times) {
        requireKeysSubsetOf(stp, FAIL_PROBLEM_KEYS, "steps[" + idx + "]");
        if (!stp.has("problem_kind") || !stp.has("reason")) {
            throw invalid("steps[" + idx + "] fail_problem 必须同时提供 problem_kind 与 reason");
        }
        JsonNode pkNode = stp.get("problem_kind");
        if (!pkNode.isTextual()) {
            throw invalid("steps[" + idx + "].problem_kind 必须为字符串");
        }
        StepProblemKind pk = StepProblemKind.tryFromLabel(pkNode.textValue())
                .orElseThrow(() -> invalid(
                        "steps[" + idx + "].problem_kind 不在 6 种允许问题白名单中: " + pkNode.textValue()
                ));

        JsonNode rsnNode = stp.get("reason");
        if (!rsnNode.isTextual() || !InstRuntimeService.isPlainTextValid(rsnNode.textValue(), false)) {
            throw invalid("steps[" + idx + "].reason 必须为合法普通文本");
        }

        return new StepSlot(
                match,
                times,
                StepAction.FAIL_PROBLEM,
                false,
                null,
                null,
                null,
                null,
                null,
                null,
                pk,
                rsnNode.textValue()
        );
    }

    private static List<String> validateNonEmptyMatPosList(JsonNode node, String where) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            throw invalid(where + " 必须是非空素材位置字符串数组");
        }
        List<String> out = new ArrayList<>(node.size());
        for (int i = 0; i < node.size(); i++) {
            JsonNode elem = node.get(i);
            if (elem == null || !elem.isTextual()) {
                throw invalid(where + "[" + i + "] 必须是素材位置字符串");
            }
            String mp = elem.textValue();
            try {
                MaterialPosition.parse(mp);
            } catch (LexException ex) {
                throw invalid(where + "[" + i + "] 素材位置词法不合法: " + mp);
            }
            out.add(mp);
        }
        return out;
    }

    private static int requirePositiveInt(JsonNode node, String where) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToInt()) {
            throw invalid(where + " 必须是正整数");
        }
        int val = node.intValue();
        if (val < 1) {
            throw invalid(where + " 必须 >= 1: " + val);
        }
        return val;
    }

    private static void requireNoNullOrEmptyContainerValues(JsonNode obj, String where) {
        for (Map.Entry<String, JsonNode> e : obj.properties()) {
            JsonNode v = e.getValue();
            if (v == null || v.isNull() || (v.isObject() && v.isEmpty()) || (v.isArray() && v.isEmpty())) {
                throw invalid(where + "." + e.getKey() + " 取值不能为 null、空对象或空数组");
            }
        }
    }

    private static void requireKeysSubsetOf(JsonNode obj, Set<String> allowedKeys, String where) {
        Iterator<String> names = obj.fieldNames();
        while (names.hasNext()) {
            String key = names.next();
            if (!allowedKeys.contains(key)) {
                throw invalid(where + " 含未允许的键: " + key);
            }
        }
    }

    private static RunException invalid(String message) {
        return new RunException(RunErrorCode.STEP_SCRIPT_INVALID, message);
    }
}
