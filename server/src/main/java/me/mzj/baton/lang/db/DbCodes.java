package me.mzj.baton.lang.db;

import me.mzj.baton.lang.model.CheckForm;
import me.mzj.baton.lang.model.CheckScope;
import me.mzj.baton.lang.model.FinalizedEntryReader;
import me.mzj.baton.lang.model.Quantity;

import java.util.Objects;

/**
 * 类型库表（{@code type_*}）列取值码与领域模型枚举/中文标签的唯一映射（对应 docs/design/db-schema.md 二、2 第 10 条）。
 */
public final class DbCodes {

    // type_design.status
    public static final String DESIGN_OPEN = "OPEN";
    public static final String DESIGN_FINALIZED = "FINALIZED";
    public static final String DESIGN_ABANDONED = "ABANDONED";

    // type_def.kind
    public static final String KIND_BUILTIN = "BUILTIN";
    public static final String KIND_STATIC = "STATIC";

    // type_version.status
    public static final String STATUS_BUILTIN = "BUILTIN";
    public static final String STATUS_DRAFT = "DRAFT";
    public static final String STATUS_FINAL = "FINAL";

    // type_version.category
    public static final String CATEGORY_VALUE = "VALUE";
    public static final String CATEGORY_COMPOSITE = "COMPOSITE";

    // type_version.upgrade_reason
    public static final String UPGRADE_SELF = "SELF";
    public static final String UPGRADE_CASCADE = "CASCADE";

    // type_field.value_mode
    public static final String VALUE_MODE_TYPE = "TYPE";
    public static final String VALUE_MODE_REF = "REF";

    // type_ref_kind / ref_kind
    public static final String REF_KIND_VERSION = "VERSION";
    public static final String REF_KIND_DRAFT = "DRAFT";
    public static final String REF_KIND_DYNAMIC = "DYNAMIC";

    // quantity
    public static final String QUANTITY_REQUIRED = "REQUIRED";
    public static final String QUANTITY_OPTIONAL = "OPTIONAL";
    public static final String QUANTITY_LIST = "LIST";

    // scope
    public static final String SCOPE_SELF = "SELF";
    public static final String SCOPE_EACH = "EACH";
    public static final String SCOPE_WHOLE = "WHOLE";

    // form
    public static final String FORM_NATURAL = "NATURAL";
    public static final String FORM_EXPRESSION = "EXPRESSION";
    public static final String FORM_BUILTIN = "BUILTIN";

    private DbCodes() {
    }

    public static String toQuantityCode(Quantity quantity) {
        Objects.requireNonNull(quantity, "quantity");
        return switch (quantity) {
            case REQUIRED -> QUANTITY_REQUIRED;
            case OPTIONAL -> QUANTITY_OPTIONAL;
            case LIST -> QUANTITY_LIST;
        };
    }

    public static Quantity fromQuantityCode(String code) {
        Objects.requireNonNull(code, "code");
        return switch (code) {
            case QUANTITY_REQUIRED -> Quantity.REQUIRED;
            case QUANTITY_OPTIONAL -> Quantity.OPTIONAL;
            case QUANTITY_LIST -> Quantity.LIST;
            default -> throw new IllegalArgumentException("未知的 quantity 取值码: " + code);
        };
    }

    public static String toScopeCode(CheckScope scope) {
        Objects.requireNonNull(scope, "scope");
        return switch (scope) {
            case SELF -> SCOPE_SELF;
            case EACH -> SCOPE_EACH;
            case WHOLE -> SCOPE_WHOLE;
        };
    }

    public static CheckScope fromScopeCode(String code) {
        Objects.requireNonNull(code, "code");
        return switch (code) {
            case SCOPE_SELF -> CheckScope.SELF;
            case SCOPE_EACH -> CheckScope.EACH;
            case SCOPE_WHOLE -> CheckScope.WHOLE;
            default -> throw new IllegalArgumentException("未知的 scope 取值码: " + code);
        };
    }

    public static String toFormCode(CheckForm form) {
        Objects.requireNonNull(form, "form");
        return switch (form) {
            case NATURAL -> FORM_NATURAL;
            case EXPRESSION -> FORM_EXPRESSION;
            case BUILTIN -> FORM_BUILTIN;
        };
    }

    public static CheckForm fromFormCode(String code) {
        Objects.requireNonNull(code, "code");
        return switch (code) {
            case FORM_NATURAL -> CheckForm.NATURAL;
            case FORM_EXPRESSION -> CheckForm.EXPRESSION;
            case FORM_BUILTIN -> CheckForm.BUILTIN;
            default -> throw new IllegalArgumentException("未知的 form 取值码: " + code);
        };
    }

    public static String toUpgradeReasonCode(String upgradeReasonLabel) {
        Objects.requireNonNull(upgradeReasonLabel, "upgradeReasonLabel");
        return switch (upgradeReasonLabel) {
            case FinalizedEntryReader.UPGRADE_SELF -> UPGRADE_SELF;
            case FinalizedEntryReader.UPGRADE_CASCADE -> UPGRADE_CASCADE;
            default -> throw new IllegalArgumentException("未知的升级原因: " + upgradeReasonLabel);
        };
    }

    public static String fromUpgradeReasonCode(String code) {
        Objects.requireNonNull(code, "code");
        return switch (code) {
            case UPGRADE_SELF -> FinalizedEntryReader.UPGRADE_SELF;
            case UPGRADE_CASCADE -> FinalizedEntryReader.UPGRADE_CASCADE;
            default -> throw new IllegalArgumentException("未知的 upgrade_reason 取值码: " + code);
        };
    }
}
