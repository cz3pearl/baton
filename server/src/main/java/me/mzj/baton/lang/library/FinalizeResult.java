package me.mzj.baton.lang.library;

import me.mzj.baton.lang.check.CheckError;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;

import java.util.List;

/**
 * 定稿操作的结果（计划 2.4，docs/tests/README.md 第三节第 6 小节）：
 * <ul>
 *   <li>未通过（{@code finalized == false}）：携带静态检查错误清单 {@code errors}，{@code versions} 为空，库状态不变；</li>
 *   <li>通过（{@code finalized == true}）：携带按自下而上定稿顺序从库中读回的新版本 {@code versions}（级联结果在 2.4 恒为空，2.5 扩充级联项）。</li>
 * </ul>
 */
public record FinalizeResult(
        boolean finalized,
        List<FinalizedEntrySpec> versions,
        List<CheckError> errors
) {

    public FinalizeResult {
        versions = versions == null ? List.of() : List.copyOf(versions);
        errors = errors == null ? List.of() : List.copyOf(errors);
    }

    public static FinalizeResult rejected(List<CheckError> errors) {
        return new FinalizeResult(false, List.of(), errors);
    }

    public static FinalizeResult succeeded(List<FinalizedEntrySpec> versions) {
        return new FinalizeResult(true, versions, List.of());
    }
}
