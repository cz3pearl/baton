package me.mzj.baton.lang.check;

import java.util.List;
import java.util.Objects;

/**
 * 校验表达式中单个值操作数的静态类型推导描述（服务 S11、S12）。
 */
sealed interface OperandType
        permits OperandType.BuiltinValueOperand,
                OperandType.PendingValueOperand,
                OperandType.StaticCompositeOperand,
                OperandType.DynamicCompositeOperand,
                OperandType.TypeMetaOperand,
                OperandType.SetLiteralOperand,
                OperandType.IndeterminateOperand {

    boolean isList();

    boolean canBeEmpty();

    record BuiltinValueOperand(String builtinName, boolean isList, boolean canBeEmpty) implements OperandType {
        public BuiltinValueOperand {
            Objects.requireNonNull(builtinName, "builtinName");
        }
    }

    record PendingValueOperand(boolean isList, boolean canBeEmpty) implements OperandType {
    }

    record StaticCompositeOperand(
            ResolvedType.TypeKey typeKey,
            boolean isList,
            boolean canBeEmpty
    ) implements OperandType {
        public StaticCompositeOperand {
            Objects.requireNonNull(typeKey, "typeKey");
        }
    }

    record DynamicCompositeOperand(
            List<String> canonicalKey,
            boolean isList,
            boolean canBeEmpty
    ) implements OperandType {
        public DynamicCompositeOperand {
            canonicalKey = List.copyOf(canonicalKey);
        }
    }

    record TypeMetaOperand(boolean isList, boolean canBeEmpty) implements OperandType {
    }

    record SetLiteralOperand(String elementBuiltinName) implements OperandType {
        public SetLiteralOperand {
            Objects.requireNonNull(elementBuiltinName, "elementBuiltinName");
        }

        @Override
        public boolean isList() {
            return false;
        }

        @Override
        public boolean canBeEmpty() {
            return false;
        }
    }

    enum IndeterminateOperand implements OperandType {
        INSTANCE;

        @Override
        public boolean isList() {
            return false;
        }

        @Override
        public boolean canBeEmpty() {
            return true;
        }
    }
}
