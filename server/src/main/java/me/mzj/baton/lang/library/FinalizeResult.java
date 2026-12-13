package me.mzj.baton.lang.library;

import me.mzj.baton.lang.check.CheckError;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;

import java.util.List;

/**
 * 定稿与预演操作的结果（计划 2.4、2.5，docs/tests/README.md 第三节第 6 小节）：
 * <ul>
 *   <li>未通过（{@code finalized == false}）：携带静态检查错误清单 {@code errors}，{@code versions}、{@code cascade} 为空，{@code cascadeDesign} 为 {@code null}；</li>
 *   <li>通过（{@code finalized == true}）：携带按自下而上定稿顺序从库中读回的新版本 {@code versions}、按自下而上顺序的级联处理结果 {@code cascade}，以及存在检查不通过项时新建的级联设计名 {@code cascadeDesign}（无则为 {@code null}）。</li>
 * </ul>
 */
public record FinalizeResult(
        boolean finalized,
        List<FinalizedEntrySpec> versions,
        List<CascadeItem> cascade,
        String cascadeDesign,
        List<CheckError> errors
) {

    public FinalizeResult {
        versions = versions == null ? List.of() : List.copyOf(versions);
        cascade = cascade == null ? List.of() : List.copyOf(cascade);
        errors = errors == null ? List.of() : List.copyOf(errors);
    }

    public static FinalizeResult rejected(List<CheckError> errors) {
        return new FinalizeResult(false, List.of(), List.of(), null, errors);
    }

    public static FinalizeResult succeeded(
            List<FinalizedEntrySpec> versions,
            List<CascadeItem> cascade,
            String cascadeDesign
    ) {
        return new FinalizeResult(true, versions, cascade, cascadeDesign, List.of());
    }
}
