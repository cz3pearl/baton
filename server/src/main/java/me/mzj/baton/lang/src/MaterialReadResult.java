package me.mzj.baton.lang.src;

import java.util.Objects;

/**
 * {@code src.read_doc} 读取结果（整份文档读取时 {@code start}、{@code end}、{@code sliceLength} 均为 {@code null}；
 * 1-based Unicode 码点闭区间切片读取时三者均非空且 {@code sliceLength == end - start + 1}）。
 */
public record MaterialReadResult(
        String doc,
        String position,
        MaterialSourceKind source,
        int charCount,
        Integer start,
        Integer end,
        Integer sliceLength,
        String replacesDoc,
        String replacedBy,
        String text
) {
    public MaterialReadResult {
        Objects.requireNonNull(doc, "doc");
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(text, "text");
        if (charCount < 1) {
            throw new IllegalArgumentException("文档码点字符总数必须 >= 1: " + charCount);
        }
        if (source == MaterialSourceKind.USER_SUPPLEMENT && replacesDoc != null) {
            throw new IllegalArgumentException("用户补充文档不得携带 replacesDoc: " + replacesDoc);
        }
        if (start == null && end == null && sliceLength == null) {
            // 整份文档读取
        } else if (start != null && end != null && sliceLength != null) {
            if (start < 1 || end < start || end > charCount) {
                throw new IllegalArgumentException(
                        "非法的素材切片范围: " + start + "~" + end + " (charCount=" + charCount + ")"
                );
            }
            if (sliceLength != end - start + 1) {
                throw new IllegalArgumentException(
                        "sliceLength (" + sliceLength + ") 必须等于 end - start + 1 (" + (end - start + 1) + ")"
                );
            }
        } else {
            throw new IllegalArgumentException("start、end、sliceLength 必须同时为空或同时非空");
        }
    }

    public boolean isSlice() {
        return start != null;
    }
}
