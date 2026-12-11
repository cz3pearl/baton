package me.mzj.baton.lang.lex;

/**
 * 实例位置或动态类型身份路径中的一段：字段标识符，可选附带实例/列表项标识（规范一、3）。
 */
public record PathSegment(String field, String id) {

    public PathSegment {
        if (!LexChars.isIdentifier(field)) {
            throw new IllegalArgumentException("非法字段标识符: " + field);
        }
        if (id != null && !LexChars.isInstanceId(id)) {
            throw new IllegalArgumentException("非法实例标识: " + id);
        }
    }

    public static PathSegment parse(String raw, LexErrorCode errorCode) {
        if (raw == null || raw.isEmpty()) {
            throw new LexException(errorCode, "路径段为空");
        }
        int open = raw.indexOf('[');
        if (open < 0) {
            if (raw.indexOf(']') >= 0 || !LexChars.isIdentifier(raw)) {
                throw new LexException(errorCode, "非法的字段路径段");
            }
            return new PathSegment(raw, null);
        }
        int close = raw.indexOf(']', open + 1);
        if (open == 0 || close != raw.length() - 1) {
            throw new LexException(errorCode, "路径段方括号位置不合法");
        }
        String fieldPart = raw.substring(0, open);
        String idPart = raw.substring(open + 1, close);
        if (!LexChars.isIdentifier(fieldPart) || !LexChars.isInstanceId(idPart)) {
            throw new LexException(errorCode, "路径段的字段或实例标识不合法");
        }
        return new PathSegment(fieldPart, idPart);
    }

    public boolean hasId() {
        return id != null;
    }

    public String format() {
        return id == null ? field : field + "[" + id + "]";
    }
}
