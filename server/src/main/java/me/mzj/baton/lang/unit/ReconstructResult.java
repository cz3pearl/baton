package me.mzj.baton.lang.unit;

import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.prob.ProblemSnapshot;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 步骤 5.8 {@code unit.reconstruct} 运行单元返回值模型（规范 {@code 五、14}，{@code docs/tests/README.md} 三、9）：
 * <ul>
 *   <li>当 {@code status == "暂缓"} 时，导出 JSON 固定 4 键顺序为
 *       {@code ["instance", "status", "unassigned", "problems"]}；</li>
 *   <li>当 {@code status} 为 {@code "通过"}、{@code "重试后通过"} 或 {@code "未通过（待引导）"} 时，导出 JSON 固定 7 键顺序为
 *       {@code ["instance", "status", "rendered_sentence", "covered", "omitted", "unassigned", "problems"]}。</li>
 * </ul>
 */
public record ReconstructResult(
        InstanceSnapshot instance,
        String status,
        String renderedSentence,
        List<CoveredEntry> covered,
        List<OmittedEntry> omitted,
        List<UnassignedRowSnapshot> unassigned,
        List<ProblemSnapshot> problems
) {

    public static final String STATUS_DEFERRED = "暂缓";
    public static final String STATUS_PASSED = "通过";
    public static final String STATUS_PASSED_AFTER_RETRY = "重试后通过";
    public static final String STATUS_FAILED_AWAITING_GUIDE = "未通过（待引导）";

    public static final Set<String> ALLOWED_STATUSES = Set.of(
            STATUS_DEFERRED,
            STATUS_PASSED,
            STATUS_PASSED_AFTER_RETRY,
            STATUS_FAILED_AWAITING_GUIDE
    );

    public ReconstructResult {
        Objects.requireNonNull(instance, "instance");
        Objects.requireNonNull(status, "status");
        if (!ALLOWED_STATUSES.contains(status)) {
            throw new IllegalArgumentException("未知的还原检查结果状态: " + status);
        }
        unassigned = List.copyOf(Objects.requireNonNull(unassigned, "unassigned"));
        problems = List.copyOf(Objects.requireNonNull(problems, "problems"));
        if (STATUS_DEFERRED.equals(status)) {
            if (renderedSentence != null || covered != null || omitted != null) {
                throw new IllegalArgumentException("暂缓状态不得携带 renderedSentence、covered 或 omitted");
            }
        } else {
            Objects.requireNonNull(renderedSentence, "renderedSentence");
            covered = List.copyOf(Objects.requireNonNull(covered, "covered"));
            omitted = List.copyOf(Objects.requireNonNull(omitted, "omitted"));
        }
    }

    public static ReconstructResult deferred(
            InstanceSnapshot instance,
            List<UnassignedRowSnapshot> unassigned,
            List<ProblemSnapshot> problems
    ) {
        return new ReconstructResult(instance, STATUS_DEFERRED, null, null, null, unassigned, problems);
    }

    public static ReconstructResult completedRound(
            InstanceSnapshot instance,
            String status,
            String renderedSentence,
            List<CoveredEntry> covered,
            List<OmittedEntry> omitted,
            List<UnassignedRowSnapshot> unassigned,
            List<ProblemSnapshot> problems
    ) {
        if (STATUS_DEFERRED.equals(status)) {
            throw new IllegalArgumentException("completedRound 不适用于暂缓状态");
        }
        return new ReconstructResult(instance, status, renderedSentence, covered, omitted, unassigned, problems);
    }

    /**
     * 还原检查“已覆盖”清单项（{@code quote} 与机械定位得到的 {@code position} 必须同现或同省）。
     */
    public record CoveredEntry(String field, String quote, String position) {
        public CoveredEntry {
            Objects.requireNonNull(field, "field");
            if ((quote == null) != (position == null)) {
                throw new IllegalArgumentException("covered 条目的 quote 与 position 必须同现或同省");
            }
        }

        public static CoveredEntry emptyFieldCovered(String field) {
            return new CoveredEntry(field, null, null);
        }

        public static CoveredEntry withLocatedQuote(String field, String quote, String position) {
            return new CoveredEntry(
                    field,
                    Objects.requireNonNull(quote, "quote"),
                    Objects.requireNonNull(position, "position")
            );
        }
    }

    /**
     * 还原检查“遗漏”清单项（固定 4 键顺序 {@code ["field", "quote", "position", "reason"]}）。
     */
    public record OmittedEntry(String field, String quote, String position, String reason) {
        public OmittedEntry {
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(quote, "quote");
            Objects.requireNonNull(position, "position");
            Objects.requireNonNull(reason, "reason");
        }
    }
}
