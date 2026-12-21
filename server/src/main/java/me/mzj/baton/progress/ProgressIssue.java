package me.mzj.baton.progress;

import java.util.Comparator;
import java.util.Map;
import java.util.Objects;

/**
 * 构建进度与交付说明核对发现的单条问题记录。
 */
public record ProgressIssue(String file, String rule, String message) {

    private static final Map<String, Integer> RULE_ORDER = Map.ofEntries(
            Map.entry("R1", 1),
            Map.entry("R2", 2),
            Map.entry("R3", 3),
            Map.entry("R4", 4),
            Map.entry("R5", 5),
            Map.entry("R6", 6),
            Map.entry("R7", 7),
            Map.entry("R8", 8),
            Map.entry("T2", 9),
            Map.entry("T3", 10),
            Map.entry("T4", 11)
    );

    public static final Comparator<ProgressIssue> COMPARATOR = Comparator
            .comparing(ProgressIssue::file)
            .thenComparingInt(issue -> ruleOrder(issue.rule()))
            .thenComparing(ProgressIssue::message);

    public ProgressIssue {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(rule, "rule");
        Objects.requireNonNull(message, "message");
        if (!RULE_ORDER.containsKey(rule)) {
            throw new IllegalArgumentException("未知的核对规则编号: " + rule);
        }
    }

    private static int ruleOrder(String rule) {
        return RULE_ORDER.get(rule);
    }
}
