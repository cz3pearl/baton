package me.mzj.baton.lang.lex;

/**
 * 素材位置：src/dN 或 src/dN/起~止（规范一、3，能力 lex.material_position）。
 */
public record MaterialPosition(int doc, Integer start, Integer end) {

    public MaterialPosition {
        if (doc < 1) {
            throw new IllegalArgumentException("文档号必须 >= 1: " + doc);
        }
        if ((start == null) != (end == null)) {
            throw new IllegalArgumentException("起止必须同时提供或同时省略");
        }
        if (start != null && (start < 1 || end < start)) {
            throw new IllegalArgumentException("非法的素材字符范围: " + start + "~" + end);
        }
    }

    public static MaterialPosition parse(String input) {
        if (input == null || !input.startsWith("src/d")) {
            throw new LexException(LexErrorCode.MATERIAL_POSITION_INVALID, "素材位置须以 src/d 开头");
        }
        String rest = input.substring("src/d".length());
        int slash = rest.indexOf('/');
        if (slash < 0) {
            int doc = LexChars.parsePositiveInt(rest, LexErrorCode.MATERIAL_POSITION_INVALID);
            return new MaterialPosition(doc, null, null);
        }
        if (rest.indexOf('/', slash + 1) >= 0) {
            throw new LexException(LexErrorCode.MATERIAL_POSITION_INVALID, "素材位置斜杠层级过多");
        }
        int doc = LexChars.parsePositiveInt(rest.substring(0, slash), LexErrorCode.MATERIAL_POSITION_INVALID);
        String range = rest.substring(slash + 1);
        int tilde = range.indexOf('~');
        if (tilde <= 0 || range.indexOf('~', tilde + 1) >= 0) {
            throw new LexException(LexErrorCode.MATERIAL_POSITION_INVALID, "素材字符范围须写作 起~止");
        }
        int start = LexChars.parsePositiveInt(range.substring(0, tilde), LexErrorCode.MATERIAL_POSITION_INVALID);
        int end = LexChars.parsePositiveInt(range.substring(tilde + 1), LexErrorCode.MATERIAL_POSITION_INVALID);
        if (start > end) {
            throw new LexException(LexErrorCode.MATERIAL_POSITION_INVALID, "素材位置起不能大于止");
        }
        return new MaterialPosition(doc, start, end);
    }

    public boolean hasRange() {
        return start != null;
    }

    public String format() {
        return start == null ? "src/d" + doc : "src/d" + doc + "/" + start + "~" + end;
    }
}
