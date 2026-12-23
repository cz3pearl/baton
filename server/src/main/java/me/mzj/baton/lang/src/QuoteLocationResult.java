package me.mzj.baton.lang.src;

import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.MaterialPosition;

import java.util.Objects;

/**
 * 步骤 4.6 {@code src.locate_quote} 原文引文唯一机械定位结果（规范一、3，计划 4.6）。
 */
public record QuoteLocationResult(
        String position,
        String doc,
        int start,
        int end,
        String quote
) {
    public QuoteLocationResult {
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(doc, "doc");
        Objects.requireNonNull(quote, "quote");

        MaterialPosition mp;
        try {
            mp = MaterialPosition.parse(position);
        } catch (LexException ex) {
            throw new IllegalArgumentException("非法的素材位置: " + position, ex);
        }
        if (!mp.hasRange() || !position.equals(mp.format())) {
            throw new IllegalArgumentException("定位结果的 position 必须为带字符起止闭区间的规范素材位置: " + position);
        }
        if (!doc.equals("src/d" + mp.doc())) {
            throw new IllegalArgumentException("doc (" + doc + ") 与 position (" + position + ") 的文档标识不一致");
        }
        if (start < 1 || start > end || start != mp.start().intValue() || end != mp.end().intValue()) {
            throw new IllegalArgumentException(
                    "start~end (" + start + "~" + end + ") 与 position (" + position + ") 不一致"
            );
        }
        if (quote.isEmpty()) {
            throw new IllegalArgumentException("引文 quote 不能为空字符串");
        }
        if (quote.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("引文 quote 不能包含 NUL 字符");
        }
        int expectedCodePoints = (end - start) + 1;
        int actualCodePoints = quote.codePointCount(0, quote.length());
        if (actualCodePoints != expectedCodePoints) {
            throw new IllegalArgumentException(
                    "引文 quote 的 Unicode 码点数 (" + actualCodePoints + ") 与区间长度 (" + expectedCodePoints + ") 不一致"
            );
        }
    }
}
