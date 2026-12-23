package me.mzj.baton.lang.inst;

import java.util.List;

/**
 * {@code inst.put_field} 类型安全输入记录及其嵌套提取结果与出处输入。
 */
public record PutFieldInput(
        String instanceId,
        String field,
        FieldStatus status,
        String providedBy,
        String provideWhen,
        boolean hasResult,
        ExtractionInput result,
        boolean hasItems,
        List<ExtractionInput> items
) {

    public PutFieldInput {
        items = items == null ? null : List.copyOf(items);
    }

    public record ExtractionInput(
            ValueKind valueKind,
            String value,
            String childInstanceId,
            String refTargetId,
            SourceInput source,
            FieldStatus status,
            String providedBy,
            String provideWhen
    ) {
    }

    public record SourceInput(
            ValueSourceKind kind,
            List<String> basisPositions,
            List<String> materials
    ) {

        public SourceInput {
            basisPositions = basisPositions == null ? null : List.copyOf(basisPositions);
            materials = materials == null ? null : List.copyOf(materials);
        }
    }
}
