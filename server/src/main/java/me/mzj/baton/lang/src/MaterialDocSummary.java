package me.mzj.baton.lang.src;

import java.util.Objects;

/**
 * 单份素材文档不含正文的摘要记录（供 {@code src.list_docs} 使用）。
 */
public record MaterialDocSummary(
        String doc,
        int docNo,
        MaterialSourceKind source,
        int charCount,
        String replacesDoc,
        String replacedBy
) {
    public MaterialDocSummary {
        Objects.requireNonNull(doc, "doc");
        Objects.requireNonNull(source, "source");
        if (docNo < 1) {
            throw new IllegalArgumentException("文档序号必须 >= 1: " + docNo);
        }
        if (!doc.equals("src/d" + docNo)) {
            throw new IllegalArgumentException("文档标识 " + doc + " 与序号 " + docNo + " 不一致");
        }
        if (charCount < 1) {
            throw new IllegalArgumentException("文档码点字符总数必须 >= 1: " + charCount);
        }
        if (source == MaterialSourceKind.USER_SUPPLEMENT && replacesDoc != null) {
            throw new IllegalArgumentException("用户补充文档不得携带 replacesDoc: " + replacesDoc);
        }
    }
}
