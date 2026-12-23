package me.mzj.baton.lang.inst;

import java.util.List;
import java.util.Objects;

/**
 * {@code inst.void_subtree} 子树作废结果（{@code voidedIds} 为本次新置作废的全部节点标识，按 {@code run_instance.id ASC} 排列）。
 */
public record VoidSubtreeResult(
        List<String> voidedIds,
        InstanceSnapshot rootVoided
) {

    public VoidSubtreeResult {
        voidedIds = List.copyOf(Objects.requireNonNull(voidedIds, "voidedIds"));
        Objects.requireNonNull(rootVoided, "rootVoided");
    }
}
