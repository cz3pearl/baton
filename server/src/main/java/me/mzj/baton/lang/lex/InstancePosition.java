package me.mzj.baton.lang.lex;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 实例位置：inst/环节[根实例标识] 或 inst/环节[根实例标识]/路径（规范一、3，能力 lex.instance_position）。
 */
public record InstancePosition(String stage, String root, List<PathSegment> path) {

    public InstancePosition {
        if (!LexChars.isIdentifier(stage)) {
            throw new IllegalArgumentException("非法的环节标识: " + stage);
        }
        if (!LexChars.isInstanceId(root)) {
            throw new IllegalArgumentException("非法的根实例标识: " + root);
        }
        if (path == null) {
            throw new IllegalArgumentException("path 不能为 null");
        }
        for (int i = 0; i < path.size() - 1; i++) {
            if (!path.get(i).hasId()) {
                throw new IllegalArgumentException("实例位置中间路径段必须带标识");
            }
        }
        path = List.copyOf(path);
    }

    public static InstancePosition parse(String input) {
        LexChars.InstLikeParts parts = LexChars.parseInstLike(
                input, "inst", LexErrorCode.INSTANCE_POSITION_INVALID
        );
        return new InstancePosition(parts.stage(), parts.root(), parts.path());
    }

    public String format() {
        String head = "inst/" + stage + "[" + root + "]";
        if (path.isEmpty()) {
            return head;
        }
        return head + "/" + path.stream().map(PathSegment::format).collect(Collectors.joining("/"));
    }
}
