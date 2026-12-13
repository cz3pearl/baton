package me.mzj.baton.lang.library;

import me.mzj.baton.lang.check.CheckError;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;

import java.util.List;
import java.util.Objects;

/**
 * 级联升级对单个上层类型的处理结果（计划 2.5，规范第七部分，docs/tests/README.md 第三节第 6 小节）。
 */
public sealed interface CascadeItem
        permits CascadeItem.Upgraded, CascadeItem.CheckFailed, CascadeItem.HasDraft, CascadeItem.Waiting {

    String RESULT_UPGRADED = "已升级";
    String RESULT_CHECK_FAILED = "检查不通过";
    String RESULT_HAS_DRAFT = "已有草稿";
    String RESULT_WAITING = "等待";

    String identifier();

    String resultLabel();

    /** 3.4 自动升版通过：新已定稿版本已落库并从库读回。 */
    record Upgraded(FinalizedEntrySpec spec) implements CascadeItem {
        public Upgraded {
            Objects.requireNonNull(spec, "spec");
        }

        @Override
        public String identifier() {
            return spec.entry().fullName();
        }

        @Override
        public String resultLabel() {
            return RESULT_UPGRADED;
        }
    }

    /** 3.4 自动升版检查不通过：生成级联草稿放入新建的“级联：&lt;触发的设计名称&gt;”并从库读回。 */
    record CheckFailed(
            String identifier,
            List<StaticTypeRef> causes,
            List<CheckError> errors,
            CompositeTypeDef entry
    ) implements CascadeItem {
        public CheckFailed {
            Objects.requireNonNull(identifier, "identifier");
            causes = List.copyOf(Objects.requireNonNull(causes, "causes"));
            errors = List.copyOf(Objects.requireNonNull(errors, "errors"));
            Objects.requireNonNull(entry, "entry");
        }

        @Override
        public String resultLabel() {
            return RESULT_CHECK_FAILED;
        }
    }

    /** 3.1 在任一进行中设计里已有草稿，不动原草稿。 */
    record HasDraft(String identifier) implements CascadeItem {
        public HasDraft {
            Objects.requireNonNull(identifier, "identifier");
        }

        @Override
        public String resultLabel() {
            return RESULT_HAS_DRAFT;
        }
    }

    /** 3.2 直接下层在本次级联中为“已有草稿”“检查不通过”或“等待”。 */
    record Waiting(String identifier) implements CascadeItem {
        public Waiting {
            Objects.requireNonNull(identifier, "identifier");
        }

        @Override
        public String resultLabel() {
            return RESULT_WAITING;
        }
    }
}
