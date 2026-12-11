package me.mzj.baton.lang.lex;

/**
 * 定义位置中的目标类型（规范一、3）：内置类型、静态类型（带或不带版本）、运行时动态类型身份 dyn/...。
 */
public sealed interface DefTargetType permits BuiltinTypeRef, StaticTypeRef, DynamicIdentityTypeRef {

    String format();
}
