package me.mzj.baton.lang.link;

import me.mzj.baton.lang.lex.DefPosition;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * 链接校验问题（规范 {@code 五、3}、{@code 五、11}，{@code docs/tests/README.md} 三、7（四））：
 * <ul>
 *   <li>{@link L1Unavailable}：{@code L1} 版本不可用，交给设计，执行未开始；</li>
 *   <li>{@link L2Conflict}：{@code L2} 版本冲突，报在入口类型本身，交给设计，执行未开始。</li>
 * </ul>
 */
public sealed interface LinkProblem extends Comparable<LinkProblem>
        permits LinkProblem.L1Unavailable, LinkProblem.L2Conflict {

    String RULE_L1 = "L1";
    String RULE_L2 = "L2";
    String KIND_UNAVAILABLE = "版本不可用";
    String KIND_CONFLICT = "版本冲突";
    String HAND_TO_DESIGN = "设计";
    String OUTCOME_NOT_STARTED = "执行未开始";

    Comparator<LinkProblem> COMPARATOR = Comparator
            .comparing(LinkProblem::rule)
            .thenComparing(p -> p.at().format())
            .thenComparing(LinkProblem::sortTarget);

    String rule();

    String kind();

    DefPosition at();

    String sortTarget();

    default String handTo() {
        return HAND_TO_DESIGN;
    }

    default String outcome() {
        return OUTCOME_NOT_STARTED;
    }

    @Override
    default int compareTo(LinkProblem other) {
        return COMPARATOR.compare(this, other);
    }

    record L1Unavailable(DefPosition at, String target) implements LinkProblem {

        public L1Unavailable {
            Objects.requireNonNull(at, "at");
            Objects.requireNonNull(target, "target");
            if (target.isEmpty()) {
                throw new IllegalArgumentException("L1 链接问题的 target 不能为空");
            }
        }

        @Override
        public String rule() {
            return RULE_L1;
        }

        @Override
        public String kind() {
            return KIND_UNAVAILABLE;
        }

        @Override
        public String sortTarget() {
            return target;
        }
    }

    record L2Conflict(DefPosition at, String conflictType, List<Integer> versions) implements LinkProblem {

        public L2Conflict {
            Objects.requireNonNull(at, "at");
            if (at.member() != null) {
                throw new IllegalArgumentException("L2 链接问题的位置须为入口类型本身（无成员）: " + at.format());
            }
            Objects.requireNonNull(conflictType, "conflictType");
            if (conflictType.isEmpty()) {
                throw new IllegalArgumentException("L2 链接问题的 conflictType 不能为空");
            }
            if (versions == null || versions.size() < 2) {
                throw new IllegalArgumentException("L2 链接问题的 versions 至少包含 2 个版本号: " + versions);
            }
            int prev = 0;
            for (Integer v : versions) {
                if (v == null || v < 1) {
                    throw new IllegalArgumentException("L2 链接问题的版本号必须为正整数: " + versions);
                }
                if (v <= prev) {
                    throw new IllegalArgumentException("L2 链接问题的 versions 必须严格升序无重复: " + versions);
                }
                prev = v;
            }
            versions = List.copyOf(versions);
        }

        @Override
        public String rule() {
            return RULE_L2;
        }

        @Override
        public String kind() {
            return KIND_CONFLICT;
        }

        @Override
        public String sortTarget() {
            return conflictType;
        }
    }
}
