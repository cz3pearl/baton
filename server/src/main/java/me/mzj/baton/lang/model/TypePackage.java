package me.mzj.baton.lang.model;

import java.util.List;
import java.util.Objects;

/**
 * 交换格式 baton-types/2 包顶层模型（交换格式第三、六节）。
 */
public record TypePackage(
        LanguageVersion languageVersion,
        PackageKind packageKind,
        DesignInfo design,
        List<ValueTypeEntry> valueTypes,
        List<CompositeTypeDef> types
) {

    public static final String FORMAT = "baton-types/2";

    public TypePackage {
        Objects.requireNonNull(languageVersion, "languageVersion");
        Objects.requireNonNull(packageKind, "packageKind");
        valueTypes = valueTypes == null ? List.of() : List.copyOf(valueTypes);
        if (types == null || types.isEmpty()) {
            throw new IllegalArgumentException("包中至少包含一个类型条目");
        }
        for (CompositeTypeDef entry : types) {
            Objects.requireNonNull(entry, "type entry");
            if (entry.identifier() == null) {
                throw new IllegalArgumentException("交换格式包中的类型条目必须包含 identifier");
            }
        }
        types = List.copyOf(types);

        if (packageKind == PackageKind.DESIGN) {
            if (design == null || !valueTypes.isEmpty()) {
                throw new IllegalArgumentException("设计包必须包含 design 且不包含 valueTypes");
            }
        } else {
            if (design != null || valueTypes.isEmpty()) {
                throw new IllegalArgumentException("内置包必须包含非空 valueTypes 且不包含 design");
            }
        }
    }
}
