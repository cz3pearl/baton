package me.mzj.baton.lang.library;

import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.TypePackage;

import java.util.List;
import java.util.Objects;

/**
 * 设计包导出结果（计划 2.7，见 {@code docs/design/import-export.md} 第二节）：
 * <ul>
 *   <li>{@code designPackage}：按设计内草稿顺序（{@code package_seq}）排列、{@code language_version} 固定为当前版本的规范设计包；</li>
 *   <li>{@code references}：本设计全部草稿在 V2 范围直接引用、本设计内无其草稿且在库中已有定稿版本的外部静态类型最新定稿版本列表（按全名升序，不含审计字段）。</li>
 * </ul>
 */
public record ExportResult(
        TypePackage designPackage,
        List<ReferencedTypeVersion> references
) {
    public ExportResult {
        Objects.requireNonNull(designPackage, "designPackage");
        references = List.copyOf(Objects.requireNonNull(references, "references"));
    }

    /**
     * 外部类型的最新已定稿版本（只含版本号与纯净类型定义，不含 {@code upgrade_reason}、{@code causes}、{@code deprecated} 等审计字段）。
     */
    public record ReferencedTypeVersion(int version, CompositeTypeDef definition) {
        public ReferencedTypeVersion {
            if (version < 1) {
                throw new IllegalArgumentException("已定稿版本号必须为正整数: " + version);
            }
            Objects.requireNonNull(definition, "definition");
            if (definition.identifier() == null) {
                throw new IllegalArgumentException("外部参考类型定义必须带有 identifier");
            }
        }
    }
}
