package me.mzj.baton.lang.capability;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Objects;

/**
 * 能力手动试验的可选诊断与输入树定位钩子（如静态检查的报错清单及在输入 JSON 树中的精确下标定位路径）。
 * 登记在 {@link RegisteredCapability} 上，由具体能力提供，验证台服务与页面按通用结构展示，不耦合具体能力名。
 */
@FunctionalInterface
public interface TrialDiagnosticsProvider {

    TrialDiagnostics inspect(JsonNode parsedInput, JsonNode okPayload);

    record DiagnosticItem(
            String rule,
            String at,
            String targetPath
    ) {
        public DiagnosticItem {
            Objects.requireNonNull(rule, "rule");
            Objects.requireNonNull(at, "at");
            targetPath = targetPath == null ? "" : targetPath;
        }
    }

    record TrialDiagnostics(
            JsonNode inputTree,
            List<DiagnosticItem> errors
    ) {
        public TrialDiagnostics {
            Objects.requireNonNull(inputTree, "inputTree");
            errors = errors == null ? List.of() : List.copyOf(errors);
        }
    }
}
