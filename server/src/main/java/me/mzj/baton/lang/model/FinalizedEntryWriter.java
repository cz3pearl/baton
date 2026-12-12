package me.mzj.baton.lang.model;

import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;

import java.util.List;
import java.util.Objects;

/**
 * 按 {@code docs/tests/README.md} 第三节第 5 小节的规范键顺序写出已定稿版本条目及条目数组。
 */
public final class FinalizedEntryWriter {

    private FinalizedEntryWriter() {
    }

    public static String writeEntry(FinalizedEntrySpec spec) {
        Objects.requireNonNull(spec, "spec");
        CanonicalJsonPrinter.Writer w = CanonicalJsonPrinter.newWriter();
        writeEntryObject(w, spec);
        return w.finishWithNewline();
    }

    public static String writeEntries(List<FinalizedEntrySpec> specs) {
        Objects.requireNonNull(specs, "specs");
        CanonicalJsonPrinter.Writer w = CanonicalJsonPrinter.newWriter();
        w.beginArray();
        for (FinalizedEntrySpec spec : specs) {
            writeEntryObject(w, spec);
        }
        w.endArray();
        return w.finishWithNewline();
    }

    public static void writeEntryObject(CanonicalJsonPrinter.Writer w, FinalizedEntrySpec spec) {
        Objects.requireNonNull(w, "w");
        Objects.requireNonNull(spec, "spec");
        CatalogEntry.FinalizedEntry entry = spec.entry();
        CompositeTypeDef def = entry.definition();
        if (def.identifier() == null) {
            throw new IllegalArgumentException("已定稿版本条目必须带有 identifier");
        }
        w.beginObject();
        w.key("identifier").stringValue(def.identifier().format());
        w.key("version").intValue(entry.version());
        w.key("upgrade_reason").stringValue(spec.upgradeReason());
        if (FinalizedEntryReader.UPGRADE_CASCADE.equals(spec.upgradeReason())) {
            w.key("causes").beginArray();
            for (StaticTypeRef cause : spec.causes()) {
                w.stringValue(cause.format());
            }
            w.endArray();
        }
        if (entry.deprecated()) {
            w.key("deprecated").rawLiteral("true");
        }
        TypePackageWriter.writeCompositeTypeBodyAfterIdentifier(w, def);
        w.endObject();
    }
}
