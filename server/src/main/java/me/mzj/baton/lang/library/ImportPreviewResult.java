package me.mzj.baton.lang.library;

import me.mzj.baton.lang.check.CheckError;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;

import java.util.List;
import java.util.Objects;

/**
 * 设计包导入预览与确认的结果模型（计划 2.7，见 {@code docs/design/import-export.md} 第五、六节）。
 */
public sealed interface ImportPreviewResult
        permits ImportPreviewResult.Valid, ImportPreviewResult.Invalid {

    String DESIGN_ACTION_CREATE = "新建";
    String DESIGN_ACTION_REPLACE = "替换";

    String DESC_ACTION_UNCHANGED = "不变";
    String DESC_ACTION_ADDED = "新增";
    String DESC_ACTION_UPDATED = "更新";
    String DESC_ACTION_CLEARED = "清除";

    String TYPE_ACTION_UNCHANGED = "不变";
    String TYPE_ACTION_MODIFIED = "修改";
    String TYPE_ACTION_ADDED = "新增";
    String TYPE_ACTION_FROM_FINALIZED = "基于已定稿";
    String TYPE_ACTION_DELETED = "删除";

    record ImportedTypeChange(String identifier, String action, Integer baseVersion) {
        public ImportedTypeChange {
            Objects.requireNonNull(identifier, "identifier");
            Objects.requireNonNull(action, "action");
        }
    }

    record Valid(
            String design,
            String designAction,
            String description,
            String descriptionAction,
            List<ImportedTypeChange> types
    ) implements ImportPreviewResult {
        public Valid {
            Objects.requireNonNull(design, "design");
            Objects.requireNonNull(designAction, "designAction");
            Objects.requireNonNull(descriptionAction, "descriptionAction");
            types = List.copyOf(Objects.requireNonNull(types, "types"));
        }

        /**
         * 按规范键顺序打印通过态预览结果 JSON（供确认时解析为 {@code RawJsonValue} 与请求携带的 {@code preview} 做严格相等比较）。
         */
        public String toCanonicalJson() {
            CanonicalJsonPrinter.Writer w = CanonicalJsonPrinter.newWriter();
            w.beginObject();
            w.key("valid").rawLiteral("true");
            w.key("design").stringValue(design);
            w.key("design_action").stringValue(designAction);
            if (description != null) {
                w.key("description").stringValue(description);
            }
            w.key("description_action").stringValue(descriptionAction);
            w.key("types").beginArray();
            for (ImportedTypeChange item : types) {
                w.beginObject();
                w.key("identifier").stringValue(item.identifier());
                w.key("action").stringValue(item.action());
                if (item.baseVersion() != null) {
                    w.key("base_version").intValue(item.baseVersion());
                }
                w.endObject();
            }
            w.endArray();
            w.endObject();
            return w.finishWithNewline();
        }
    }

    record Invalid(List<CheckError> errors) implements ImportPreviewResult {
        public Invalid {
            errors = List.copyOf(Objects.requireNonNull(errors, "errors"));
        }
    }
}
