package me.mzj.baton.lang.model;

import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.TypePackageReader.ContainerKind;
import me.mzj.baton.lang.model.TypePackageReader.ObjectSpec;
import me.mzj.baton.lang.model.TypePackageReader.RawArray;
import me.mzj.baton.lang.model.TypePackageReader.RawJsonValue;
import me.mzj.baton.lang.model.TypePackageReader.RawNull;
import me.mzj.baton.lang.model.TypePackageReader.RawObject;
import me.mzj.baton.lang.model.TypePackageReader.RawString;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 类型库操作的输入读入器（计划 2.3–2.5），只做“第 1 步：格式”（含 {@code TYPE_BUILTIN}、{@code TYPE_INVALID}），
 * 对应 docs/tests/README.md 第三节第 6 小节。传入的文本是去掉 {@code state} 之后的操作输入原文。
 * <p>
 * {@code abandon_design}、{@code delete_draft}、{@code finalize}、{@code preview}、{@code deprecate}、{@code delete_version}
 * 不报 {@code FORMAT_*} 错误：缺少 {@code design} 或不是字符串读成 {@code null}（由状态检查报 {@code DESIGN_NOT_FOUND}）；
 * {@code identifier} 或 {@code name} 缺失、不是字符串、写法不合或是动态类型报 {@code TYPE_INVALID}，内置类型报 {@code TYPE_BUILTIN}。
 */
public final class LibraryInputReader {

    private static final ObjectSpec CREATE_DESIGN_SPEC = new ObjectSpec(
            List.of("name"),
            Set.of("description"),
            Set.of(),
            Map.of()
    );

    private static final ObjectSpec CREATE_DRAFT_SPEC = new ObjectSpec(
            List.of("design"),
            Set.of(),
            Set.of("identifier", "entry"),
            Map.of("entry", ContainerKind.OBJECT)
    );

    private static final ObjectSpec SAVE_DRAFT_SPEC = new ObjectSpec(
            List.of("design", "entry"),
            Set.of(),
            Set.of(),
            Map.of("entry", ContainerKind.OBJECT)
    );

    private static final Set<String> IMPORT_PREVIEW_KEYS = Set.of("package", "text");
    private static final Set<String> IMPORT_CONFIRM_KEYS = Set.of("package", "text", "preview");

    public record CreateDesign(String name, String description) {
    }

    /**
     * {@code identifier} 与 {@code entry} 恰有一个非空。
     */
    public record CreateDraft(String design, StaticTypeRef identifier, CompositeTypeDef entry) {
    }

    public record SaveDraft(String design, CompositeTypeDef entry) {
    }

    public record AbandonDesign(String design) {
    }

    public record DeleteDraft(String design, StaticTypeRef identifier) {
    }

    public record FinalizeDesign(String design) {
    }

    /**
     * {@code deprecate} 与 {@code delete_version} 的目标类型引用，同时保留输入原文 {@code rawName}。
     */
    public record VersionTarget(String rawName, StaticTypeRef target) {
    }

    public record ExportDesign(String design) {
    }

    public record ImportPreview(TypePackage designPackage) {
    }

    public record ImportConfirm(TypePackage designPackage, RawObject preview) {
    }

    private LibraryInputReader() {
    }

    public static CreateDesign readCreateDesign(String jsonText) {
        RawObject obj = TypePackageReader.validateSteps1And2(TypePackageReader.parseStrictJson(jsonText), CREATE_DESIGN_SPEC);
        String name = TypePackageReader.requirePureText(obj.get("name"));
        String description = obj.has("description") ? TypePackageReader.requirePureText(obj.get("description")) : null;
        return new CreateDesign(name, description);
    }

    public static CreateDraft readCreateDraft(String jsonText) {
        RawObject obj = TypePackageReader.validateSteps1And2(TypePackageReader.parseStrictJson(jsonText), CREATE_DRAFT_SPEC);
        if (obj.has("identifier") == obj.has("entry")) {
            throw TypePackageReader.structureInvalid("identifier 与 entry 必须且只能写一个");
        }
        String design = requireDesignName(obj);
        if (obj.has("identifier")) {
            return new CreateDraft(design, readTypeIdentifier(obj.get("identifier")), null);
        }
        return new CreateDraft(design, null, TypePackageReader.readCompositeTypeEntry(obj.get("entry"), false, true));
    }

    public static SaveDraft readSaveDraft(String jsonText) {
        RawObject obj = TypePackageReader.validateSteps1And2(TypePackageReader.parseStrictJson(jsonText), SAVE_DRAFT_SPEC);
        String design = requireDesignName(obj);
        return new SaveDraft(design, TypePackageReader.readCompositeTypeEntry(obj.get("entry"), false, true));
    }

    public static AbandonDesign readAbandonDesign(String jsonText) {
        return new AbandonDesign(optionalDesign(objectOf(jsonText)));
    }

    public static DeleteDraft readDeleteDraft(String jsonText) {
        RawObject obj = objectOf(jsonText);
        StaticTypeRef identifier = readTypeIdentifier(obj.get("identifier"));
        return new DeleteDraft(optionalDesign(obj), identifier);
    }

    public static FinalizeDesign readFinalizeDesign(String jsonText) {
        return new FinalizeDesign(optionalDesign(objectOf(jsonText)));
    }

    public static ExportDesign readExportDesign(String jsonText) {
        return new ExportDesign(optionalDesign(objectOf(jsonText)));
    }

    public static ImportPreview readImportPreview(String jsonText) {
        return new ImportPreview(parseImportInput(jsonText, false).designPackage());
    }

    public static ImportConfirm readImportConfirm(String jsonText) {
        return parseImportInput(jsonText, true);
    }

    public static VersionTarget readVersionTarget(String jsonText) {
        RawObject obj = objectOf(jsonText);
        if (!(obj.get("name") instanceof RawString s)) {
            throw new ModelFormatException(ModelErrorCode.TYPE_INVALID, "类型版本名称必须是字符串");
        }
        TypeRef ref;
        try {
            ref = TypeRef.parse(s.value());
        } catch (LexException ex) {
            throw new ModelFormatException(ModelErrorCode.TYPE_INVALID, "非法的类型全名: " + s.value(), ex);
        }
        return switch (ref) {
            case DynamicFieldTypeRef ignored ->
                    throw new ModelFormatException(ModelErrorCode.TYPE_INVALID, "不接受动态类型写法: " + s.value());
            case BuiltinTypeRef ignored ->
                    throw new ModelFormatException(ModelErrorCode.TYPE_BUILTIN, "内置类型没有版本: " + s.value());
            case StaticTypeRef st -> new VersionTarget(s.value(), st);
        };
    }

    /**
     * 读入一份草稿条目（预置状态里设计内的草稿用）：四步格式检查，identifier 须是不带版本的静态类型全名。
     */
    public static CompositeTypeDef readDraftEntry(String jsonText) {
        return TypePackageReader.readCompositeTypeEntry(TypePackageReader.parseStrictJson(jsonText), false, true);
    }

    /**
     * 类型全名（不带版本）：缺失、不是字符串、写法不合、带版本号或是动态类型报 {@code TYPE_INVALID}；内置类型报 {@code TYPE_BUILTIN}。
     */
    static StaticTypeRef readTypeIdentifier(RawJsonValue node) {
        if (!(node instanceof RawString s)) {
            throw new ModelFormatException(ModelErrorCode.TYPE_INVALID, "类型全名必须是字符串");
        }
        TypeRef ref;
        try {
            ref = TypeRef.parse(s.value());
        } catch (LexException ex) {
            throw new ModelFormatException(ModelErrorCode.TYPE_INVALID, "非法的类型全名: " + s.value(), ex);
        }
        if (ref instanceof BuiltinTypeRef) {
            throw new ModelFormatException(ModelErrorCode.TYPE_BUILTIN, "内置类型不能建草稿、保存或删除草稿: " + s.value());
        }
        if (ref instanceof StaticTypeRef st && st.version() == null) {
            return st;
        }
        throw new ModelFormatException(ModelErrorCode.TYPE_INVALID, "只接受不带版本号的静态类型全名: " + s.value());
    }

    private static String requireDesignName(RawObject obj) {
        if (!(obj.get("design") instanceof RawString s)) {
            throw TypePackageReader.valueInvalid("design 必须是字符串");
        }
        return s.value();
    }

    private static String optionalDesign(RawObject obj) {
        return obj.get("design") instanceof RawString s ? s.value() : null;
    }

    private static RawObject objectOf(String jsonText) {
        RawJsonValue root = TypePackageReader.parseStrictJson(jsonText);
        if (!(root instanceof RawObject obj)) {
            throw TypePackageReader.structureInvalid("操作输入必须是 JSON 对象");
        }
        return obj;
    }

    private static ImportConfirm parseImportInput(String jsonText, boolean requirePreview) {
        RawJsonValue root = TypePackageReader.parseStrictJson(jsonText);
        if (!(root instanceof RawObject obj) || obj.fields().isEmpty()) {
            throw TypePackageReader.structureInvalid("导入请求必须是 JSON 非空对象");
        }
        for (Map.Entry<String, RawJsonValue> e : obj.fields().entrySet()) {
            String key = e.getKey();
            RawJsonValue val = e.getValue();
            if (requirePreview && "preview".equals(key)) {
                if (!(val instanceof RawObject)) {
                    throw TypePackageReader.structureInvalid("preview 必须是 JSON 对象");
                }
            } else {
                if (val instanceof RawNull
                        || (val instanceof RawArray arr && arr.elements().isEmpty())
                        || (val instanceof RawObject sub && sub.fields().isEmpty())) {
                    throw TypePackageReader.structureInvalid("字段值不能为 null、空数组或空对象: " + key);
                }
            }
        }
        if (obj.has("package") && !(obj.get("package") instanceof RawObject)) {
            throw TypePackageReader.structureInvalid("package 必须是 JSON 对象");
        }
        Set<String> allowed = requirePreview ? IMPORT_CONFIRM_KEYS : IMPORT_PREVIEW_KEYS;
        for (String key : obj.fields().keySet()) {
            if (!allowed.contains(key)) {
                throw new ModelFormatException(ModelErrorCode.FORMAT_KEY_UNKNOWN, "请求包含未知字段: " + key);
            }
        }
        if (requirePreview && !obj.has("preview")) {
            throw new ModelFormatException(ModelErrorCode.FORMAT_KEY_MISSING, "导入确认请求缺少必填字段: preview");
        }
        if (obj.has("package") == obj.has("text")) {
            throw TypePackageReader.structureInvalid("package 与 text 必须且只能写一个");
        }
        TypePackage pkg;
        if (obj.has("text")) {
            if (!(obj.get("text") instanceof RawString s)) {
                throw TypePackageReader.valueInvalid("text 必须是字符串");
            }
            pkg = TypePackageReader.read(s.value());
        } else {
            pkg = TypePackageReader.readPackage(obj.get("package"));
        }
        if (pkg.packageKind() != PackageKind.DESIGN) {
            throw new ModelFormatException(ModelErrorCode.FORMAT_UNSUPPORTED, "只能导入设计包，不接受内置包");
        }
        RawObject preview = requirePreview ? (RawObject) obj.get("preview") : null;
        return new ImportConfirm(pkg, preview);
    }
}
