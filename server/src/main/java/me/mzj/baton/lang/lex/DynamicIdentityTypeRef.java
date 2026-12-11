package me.mzj.baton.lang.lex;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 定义位置上的动态类型运行时身份：dyn/环节[根实例标识]/路径（规范一、3，二、3）。
 * 路径至少一段，前面经过的段必须带标识，最后一段是定义字段、不带标识。
 */
public record DynamicIdentityTypeRef(String stage, String root, List<PathSegment> path) implements DefTargetType {

    public DynamicIdentityTypeRef {
        if (!LexChars.isIdentifier(stage)) {
            throw new IllegalArgumentException("非法的环节标识: " + stage);
        }
        if (!LexChars.isInstanceId(root)) {
            throw new IllegalArgumentException("非法的根实例标识: " + root);
        }
        if (path == null || path.isEmpty()) {
            throw new IllegalArgumentException("动态类型身份必须至少包含一段定义字段路径");
        }
        for (int i = 0; i < path.size() - 1; i++) {
            if (!path.get(i).hasId()) {
                throw new IllegalArgumentException("动态类型身份中间路径段必须带实例标识");
            }
        }
        if (path.get(path.size() - 1).hasId()) {
            throw new IllegalArgumentException("动态类型身份末段是定义字段，不带标识");
        }
        path = List.copyOf(path);
    }

    static DynamicIdentityTypeRef parse(String input, LexErrorCode errorCode) {
        LexChars.InstLikeParts parts = LexChars.parseInstLike(input, "dyn", errorCode);
        if (parts.path().isEmpty() || parts.path().get(parts.path().size() - 1).hasId()) {
            throw new LexException(errorCode, "动态类型身份路径末段须为不带标识的定义字段");
        }
        return new DynamicIdentityTypeRef(parts.stage(), parts.root(), parts.path());
    }

    @Override
    public String format() {
        return "dyn/" + stage + "[" + root + "]/"
                + path.stream().map(PathSegment::format).collect(Collectors.joining("/"));
    }
}
