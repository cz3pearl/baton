package me.mzj.baton.lang.model;

import java.util.Objects;

/**
 * 将 {@link TypePackage} 按交换格式第三、四、六、八节的规范写法序列化为 JSON 字符串。
 */
public final class TypePackageWriter {

    private TypePackageWriter() {
    }

    public static String write(TypePackage pkg) {
        Objects.requireNonNull(pkg, "pkg");
        CanonicalJsonPrinter.Writer w = CanonicalJsonPrinter.newWriter();
        w.beginObject();
        w.key("format").stringValue(TypePackage.FORMAT);
        w.key("language_version").stringValue(pkg.languageVersion().format());
        w.key("package").stringValue(pkg.packageKind().label());

        if (pkg.packageKind() == PackageKind.DESIGN) {
            DesignInfo design = pkg.design();
            w.key("design").beginObject();
            w.key("name").stringValue(design.name());
            if (design.description() != null) {
                w.key("description").stringValue(design.description());
            }
            w.endObject();
        } else {
            w.key("value_types").beginArray();
            for (ValueTypeEntry vt : pkg.valueTypes()) {
                w.beginObject();
                w.key("identifier").stringValue(vt.identifier().format());
                w.key("name").stringValue(vt.name());
                if (vt.description() != null) {
                    w.key("description").stringValue(vt.description());
                }
                w.endObject();
            }
            w.endArray();
        }

        w.key("types").beginArray();
        for (CompositeTypeDef type : pkg.types()) {
            writeCompositeType(w, type);
        }
        w.endArray();
        w.endObject();
        return w.finishWithNewline();
    }

    /**
     * 把单个类型条目写成规范写法的 JSON 文本（键序同包内的类型条目；草稿条目、状态快照用）。
     */
    public static String writeTypeEntry(CompositeTypeDef type) {
        Objects.requireNonNull(type, "type");
        CanonicalJsonPrinter.Writer w = CanonicalJsonPrinter.newWriter();
        writeCompositeType(w, type);
        return w.finishWithNewline();
    }

    /**
     * 把导出结果中的单条外部参考（最新已定稿版本，不含审计字段）写入 {@link CanonicalJsonPrinter.Writer}。
     */
    public static void writeReferencedTypeObject(CanonicalJsonPrinter.Writer w, int version, CompositeTypeDef type) {
        Objects.requireNonNull(w, "w");
        Objects.requireNonNull(type, "type");
        if (type.identifier() == null) {
            throw new IllegalArgumentException("外部参考类型条目必须带有 identifier");
        }
        w.beginObject();
        w.key("identifier").stringValue(type.identifier().format());
        w.key("version").intValue(version);
        writeCompositeTypeBodyAfterIdentifier(w, type);
        w.endObject();
    }

    private static void writeCompositeType(CanonicalJsonPrinter.Writer w, CompositeTypeDef type) {
        if (type.identifier() == null) {
            throw new IllegalArgumentException("写出交换格式包时类型条目必须带有 identifier");
        }
        w.beginObject();
        w.key("identifier").stringValue(type.identifier().format());
        writeCompositeTypeBodyAfterIdentifier(w, type);
        w.endObject();
    }

    static void writeCompositeTypeBodyAfterIdentifier(CanonicalJsonPrinter.Writer w, CompositeTypeDef type) {
        w.key("name").stringValue(type.name());
        if (type.description() != null) {
            w.key("description").stringValue(type.description());
        }
        if (!type.params().isEmpty()) {
            w.key("params").beginArray();
            for (ParamDef p : type.params()) {
                w.beginObject();
                w.key("identifier").stringValue(p.identifier().format());
                w.key("name").stringValue(p.name());
                w.key("quantity").stringValue(p.quantity().label());
                w.key("type").stringValue(p.type().format());
                w.endObject();
            }
            w.endArray();
        }
        w.key("sentence").stringValue(type.sentence());
        w.key("fields").beginArray();
        for (FieldDef f : type.fields()) {
            writeField(w, f);
        }
        w.endArray();
        if (!type.typeChecks().isEmpty()) {
            w.key("type_checks").beginArray();
            for (CheckDef c : type.typeChecks()) {
                writeCheck(w, c);
            }
            w.endArray();
        }
    }

    private static void writeField(CanonicalJsonPrinter.Writer w, FieldDef f) {
        w.beginObject();
        w.key("identifier").stringValue(f.identifier().format());
        w.key("name").stringValue(f.name());
        w.key("quantity").stringValue(f.quantity().label());
        if (f.listSpec() != null) {
            w.key("list_spec").beginObject();
            w.key("min_items").intValue(f.listSpec().minItems());
            if (f.listSpec().maxItems() != null) {
                w.key("max_items").intValue(f.listSpec().maxItems());
            }
            w.endObject();
        }
        if (f.type() != null) {
            w.key("type").stringValue(f.type().format());
        } else {
            w.key("ref_target").stringValue(f.refTarget().format());
        }
        if (!f.arguments().isEmpty()) {
            w.key("arguments").beginArray();
            for (ArgumentDef a : f.arguments()) {
                w.beginObject();
                w.key("param").stringValue(a.param().format());
                w.key("value").stringValue(a.value());
                w.endObject();
            }
            w.endArray();
        }
        if (f.description() != null) {
            w.key("description").stringValue(f.description());
        }
        if (!f.fieldChecks().isEmpty()) {
            w.key("field_checks").beginArray();
            for (CheckDef c : f.fieldChecks()) {
                writeCheck(w, c);
            }
            w.endArray();
        }
        w.endObject();
    }

    private static void writeCheck(CanonicalJsonPrinter.Writer w, CheckDef c) {
        w.beginObject();
        w.key("scope").stringValue(c.scope().label());
        w.key("form").stringValue(c.form().label());
        w.key("content").stringValue(c.content());
        w.endObject();
    }
}
