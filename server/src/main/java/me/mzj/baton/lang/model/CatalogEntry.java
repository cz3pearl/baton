package me.mzj.baton.lang.model;

import me.mzj.baton.lang.lex.BuiltinTypeRef;

import java.util.Objects;

/**
 * 类型目录查找返回的条目：区分内置基础值类型、内置复合定义格式、草稿及预留的第 2 阶段已定稿版本。
 */
public sealed interface CatalogEntry
        permits CatalogEntry.BuiltinEntry,
                CatalogEntry.DraftEntry,
                CatalogEntry.FinalizedEntry {

    String fullName();

    String name();

    TypeStatus status();

    sealed interface BuiltinEntry extends CatalogEntry
            permits BuiltinValue, BuiltinComposite {

        BuiltinTypeRef ref();

        @Override
        default String fullName() {
            return ref().name();
        }

        @Override
        default TypeStatus status() {
            return TypeStatus.BUILTIN;
        }
    }

    record BuiltinValue(ValueTypeEntry definition) implements BuiltinEntry {
        public BuiltinValue {
            Objects.requireNonNull(definition, "definition");
        }

        @Override
        public BuiltinTypeRef ref() {
            return definition.identifier();
        }

        @Override
        public String name() {
            return definition.name();
        }
    }

    record BuiltinComposite(CompositeTypeDef definition) implements BuiltinEntry {
        public BuiltinComposite {
            Objects.requireNonNull(definition, "definition");
            if (!(definition.identifier() instanceof BuiltinTypeRef)) {
                throw new IllegalArgumentException("内置复合类型条目的 identifier 必须为 BuiltinTypeRef");
            }
        }

        @Override
        public BuiltinTypeRef ref() {
            return (BuiltinTypeRef) definition.identifier();
        }

        @Override
        public String name() {
            return definition.name();
        }
    }

    record DraftEntry(String designName, CompositeTypeDef definition) implements CatalogEntry {
        public DraftEntry {
            Objects.requireNonNull(designName, "designName");
            Objects.requireNonNull(definition, "definition");
            if (definition.identifier() == null) {
                throw new IllegalArgumentException("目录中的草稿条目必须带有 identifier");
            }
        }

        @Override
        public String fullName() {
            return definition.identifier().format();
        }

        @Override
        public String name() {
            return definition.name();
        }

        @Override
        public TypeStatus status() {
            return TypeStatus.DRAFT;
        }
    }

    record FinalizedEntry(
            int version,
            boolean deprecated,
            CompositeTypeDef definition
    ) implements CatalogEntry {
        public FinalizedEntry {
            if (version < 1) {
                throw new IllegalArgumentException("已定稿版本号必须 >= 1: " + version);
            }
            Objects.requireNonNull(definition, "definition");
            if (definition.identifier() == null) {
                throw new IllegalArgumentException("已定稿条目必须带有 identifier");
            }
        }

        @Override
        public String fullName() {
            return definition.identifier().format();
        }

        @Override
        public String name() {
            return definition.name();
        }

        @Override
        public TypeStatus status() {
            return TypeStatus.FINALIZED;
        }
    }
}
