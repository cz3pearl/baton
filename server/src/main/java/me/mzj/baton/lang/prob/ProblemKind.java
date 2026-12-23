package me.mzj.baton.lang.prob;

import me.mzj.baton.lang.inst.FieldStatus;

import java.util.Objects;
import java.util.Optional;

/**
 * 规范五、11 全部 14 种问题配置枚举（固定按规范问题表原顺序声明）。
 */
public enum ProblemKind {
    MISSING(
            "MISSING",
            "缺失",
            ProblemPhase.FILLING,
            ProblemDefaultAction.LOOKUP_OR_RELIST,
            "值：按查找顺序接着找（回查、推断）。列表：重新列项",
            ProblemHandTo.USER,
            true,
            FieldStatus.AWAITING_GUIDE
    ),
    SOURCE_INVALID(
            "SOURCE_INVALID",
            "来源不成立",
            ProblemPhase.FILLING,
            ProblemDefaultAction.REVOKE_AND_NEXT_LOOKUP,
            "撤销这个值，按查找顺序从下一步接着找",
            ProblemHandTo.USER,
            true,
            FieldStatus.AWAITING_GUIDE
    ),
    UNCLEAR(
            "UNCLEAR",
            "不清楚",
            ProblemPhase.FILLING,
            ProblemDefaultAction.REEXTRACT_OR_ASK_REL_TIME,
            "重新抽取（列表重新列项；相对时间无法比较的，不重试，直接请用户确认两者的先后）",
            ProblemHandTo.USER,
            true,
            FieldStatus.AWAITING_GUIDE
    ),
    CONTRADICTION(
            "CONTRADICTION",
            "矛盾",
            ProblemPhase.FILLING,
            ProblemDefaultAction.REEXTRACT_UNUSED_OR_REGENERATE,
            "涉及的字段还没有被后面的字段用到的，只重新抽取这些字段；否则本实例重新生成",
            ProblemHandTo.USER,
            true,
            FieldStatus.AWAITING_GUIDE
    ),
    OMISSION(
            "OMISSION",
            "遗漏",
            ProblemPhase.FILLING,
            ProblemDefaultAction.REGENERATE_INSTANCE,
            "本实例重新生成",
            ProblemHandTo.USER,
            true,
            FieldStatus.AWAITING_GUIDE
    ),
    INCOMPLETE_LIST(
            "INCOMPLETE_LIST",
            "未列全",
            ProblemPhase.FILLING,
            ProblemDefaultAction.RELIST,
            "重新列项",
            ProblemHandTo.USER,
            true,
            FieldStatus.AWAITING_GUIDE
    ),
    DEFINITION_FAILED(
            "DEFINITION_FAILED",
            "定义失败",
            ProblemPhase.FILLING,
            ProblemDefaultAction.REDEFINE_AND_DIAGNOSE,
            "带着失败原因重新定义；仍不通过就排查原因：素材原因转为缺失或矛盾直接交给用户，定义原因交给设计",
            ProblemHandTo.DESIGN,
            true,
            FieldStatus.BLOCKED
    ),
    DUPLICATE(
            "DUPLICATE",
            "重复",
            ProblemPhase.FILLING,
            ProblemDefaultAction.RELIST_NO_MERGE,
            "不合并，重新列项",
            ProblemHandTo.DESIGN,
            true,
            FieldStatus.BLOCKED
    ),
    NON_CONVERGENT(
            "NON_CONVERGENT",
            "不收敛",
            ProblemPhase.FILLING,
            ProblemDefaultAction.RELOCATE_OR_REDEFINE,
            "重新定位出处或重新定义（超过上限的不重试）",
            ProblemHandTo.DESIGN,
            true,
            FieldStatus.BLOCKED
    ),
    UNASSIGNED(
            "UNASSIGNED",
            "未归属",
            ProblemPhase.FILLING,
            ProblemDefaultAction.BUBBLE_TO_PARENT,
            "逐层交给上层，上层已经覆盖的就消去",
            ProblemHandTo.DESIGN,
            false,
            null
    ),
    UNDER_DISPATCHED(
            "UNDER_DISPATCHED",
            "派发不足",
            ProblemPhase.FILLING,
            ProblemDefaultAction.ADOPT_AND_REPORT,
            "回查核验通过后照常采用",
            ProblemHandTo.DESIGN,
            false,
            null
    ),
    VERSION_UNAVAILABLE(
            "VERSION_UNAVAILABLE",
            "版本不可用",
            ProblemPhase.LINK,
            ProblemDefaultAction.NONE,
            "无自动处理",
            ProblemHandTo.DESIGN,
            false,
            null
    ),
    VERSION_CONFLICT(
            "VERSION_CONFLICT",
            "版本冲突",
            ProblemPhase.LINK,
            ProblemDefaultAction.NONE,
            "无自动处理",
            ProblemHandTo.DESIGN,
            false,
            null
    ),
    INPUT_MISMATCH(
            "INPUT_MISMATCH",
            "输入不匹配",
            ProblemPhase.LINK,
            ProblemDefaultAction.NONE,
            "无自动处理",
            ProblemHandTo.UPSTREAM,
            false,
            null
    );

    private final String code;
    private final String label;
    private final ProblemPhase phase;
    private final ProblemDefaultAction defaultAction;
    private final String defaultTreatment;
    private final ProblemHandTo defaultHandTo;
    private final boolean blocksField;
    private final FieldStatus targetFieldStatus;

    ProblemKind(
            String code,
            String label,
            ProblemPhase phase,
            ProblemDefaultAction defaultAction,
            String defaultTreatment,
            ProblemHandTo defaultHandTo,
            boolean blocksField,
            FieldStatus targetFieldStatus
    ) {
        this.code = Objects.requireNonNull(code, "code");
        this.label = Objects.requireNonNull(label, "label");
        this.phase = Objects.requireNonNull(phase, "phase");
        this.defaultAction = Objects.requireNonNull(defaultAction, "defaultAction");
        this.defaultTreatment = Objects.requireNonNull(defaultTreatment, "defaultTreatment");
        this.defaultHandTo = Objects.requireNonNull(defaultHandTo, "defaultHandTo");
        if (blocksField && targetFieldStatus == null) {
            throw new IllegalArgumentException("阻塞字段的问题种类必须声明 targetFieldStatus: " + code);
        }
        if (!blocksField && targetFieldStatus != null) {
            throw new IllegalArgumentException("不阻塞字段的问题种类不能声明 targetFieldStatus: " + code);
        }
        this.blocksField = blocksField;
        this.targetFieldStatus = targetFieldStatus;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public ProblemPhase phase() {
        return phase;
    }

    public ProblemDefaultAction defaultAction() {
        return defaultAction;
    }

    public String defaultTreatment() {
        return defaultTreatment;
    }

    public ProblemHandTo defaultHandTo() {
        return defaultHandTo;
    }

    public boolean blocksField() {
        return blocksField;
    }

    public FieldStatus targetFieldStatus() {
        return targetFieldStatus;
    }

    public boolean isLinkPhase() {
        return phase == ProblemPhase.LINK;
    }

    public static ProblemKind fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("问题种类码不能为空");
        }
        for (ProblemKind item : values()) {
            if (item.code.equals(code)) {
                return item;
            }
        }
        throw new IllegalArgumentException("未知的问题种类码: " + code);
    }

    public static Optional<ProblemKind> tryFromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (ProblemKind item : values()) {
            if (item.label.equals(label)) {
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }
}
