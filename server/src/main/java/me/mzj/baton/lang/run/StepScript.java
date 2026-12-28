package me.mzj.baton.lang.run;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * {@code baton-step-script/1} 解析并校验后的不可变骨架步骤脚本模型
 *（{@code docs/tests/README.md} 三、9（六））。
 */
public record StepScript(List<StepSlot> steps) {

    public static final String FORMAT_VERSION = "baton-step-script/1";
    public static final int MAX_SLOT_TIMES = 1000;

    public StepScript {
        steps = List.copyOf(Objects.requireNonNull(steps, "steps"));
    }

    /**
     * 步骤脚本的五种确定性动作枚举。
     */
    public enum StepAction {
        CONFIRM_LITERAL("confirm_literal"),
        CONFIRM_EMPTY("confirm_empty"),
        CONFIRM_REF("confirm_ref"),
        CONFIRM_COMPOSITE("confirm_composite"),
        FAIL_PROBLEM("fail_problem");

        private final String wireName;

        StepAction(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static Optional<StepAction> tryFromWireName(String wireName) {
            if (wireName == null) {
                return Optional.empty();
            }
            for (StepAction item : values()) {
                if (item.wireName.equals(wireName)) {
                    return Optional.of(item);
                }
            }
            return Optional.empty();
        }
    }

    /**
     * {@code fail_problem} 允许触发的 6 种问题种类白名单枚举。
     */
    public enum StepProblemKind {
        MISSING("缺失"),
        UNCLEAR("不清楚"),
        CONTRADICTION("矛盾"),
        OMISSION("遗漏"),
        INCOMPLETE_LIST("未列全"),
        DUPLICATE("重复");

        private final String label;

        StepProblemKind(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }

        public static Optional<StepProblemKind> tryFromLabel(String label) {
            if (label == null) {
                return Optional.empty();
            }
            for (StepProblemKind item : values()) {
                if (item.label.equals(label)) {
                    return Optional.of(item);
                }
            }
            return Optional.empty();
        }
    }

    /**
     * 槽位匹配条件（{@code field} 必填；{@code type} 与 {@code instancePosition} 可选消歧）。
     */
    public record StepMatch(String field, String type, String instancePosition) {
        public StepMatch {
            Objects.requireNonNull(field, "field");
        }
    }

    /**
     * 单条不可变脚本步骤槽位。
     */
    public record StepSlot(
            StepMatch match,
            int times,
            StepAction action,
            boolean literalList,
            String scalarValue,
            List<String> listValues,
            Integer targetIndex,
            List<Integer> targetIndices,
            List<String> materials,
            List<List<String>> itemMaterials,
            StepProblemKind problemKind,
            String reason
    ) {
        public StepSlot {
            Objects.requireNonNull(match, "match");
            if (times < 1 || times > MAX_SLOT_TIMES) {
                throw new IllegalArgumentException("times 必须在 1.." + MAX_SLOT_TIMES + " 之间: " + times);
            }
            Objects.requireNonNull(action, "action");
            listValues = listValues == null ? null : List.copyOf(listValues);
            targetIndices = targetIndices == null ? null : List.copyOf(targetIndices);
            materials = materials == null ? null : List.copyOf(materials);
            if (itemMaterials != null) {
                itemMaterials = itemMaterials.stream().map(List::copyOf).toList();
            }
        }
    }
}
