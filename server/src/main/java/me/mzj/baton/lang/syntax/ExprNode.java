package me.mzj.baton.lang.syntax;

import java.util.List;
import java.util.Objects;

/**
 * 表达式语法树（对应 docs/tests/README.md 第三节第 2 小节 {@code syntax.expression} 的六种结点）。
 */
public sealed interface ExprNode
        permits ExprNode.BinaryCondition,
                ExprNode.EmptyCondition,
                ExprNode.NotExpr,
                ExprNode.AndExpr,
                ExprNode.OrExpr,
                ExprNode.GroupExpr {

    /**
     * 二元条件：{@code {"op": ..., "left": <值结点>, "right": <值结点>}}。
     */
    record BinaryCondition(SyntaxSymbols.BinaryOp op, ValueNode left, ValueNode right) implements ExprNode {
        public BinaryCondition {
            Objects.requireNonNull(op, "op");
            Objects.requireNonNull(left, "left");
            Objects.requireNonNull(right, "right");
        }
    }

    /**
     * 为空 / 不为空条件：{@code {"op": "为空"|"不为空", "operand": <名字值结点>}}。
     */
    record EmptyCondition(SyntaxSymbols.EmptyOp op, ValueNode.NameValue operand) implements ExprNode {
        public EmptyCondition {
            Objects.requireNonNull(op, "op");
            Objects.requireNonNull(operand, "operand");
        }
    }

    /**
     * 否定：{@code {"not": <子结点>}}。
     */
    record NotExpr(ExprNode operand) implements ExprNode {
        public NotExpr {
            Objects.requireNonNull(operand, "operand");
        }
    }

    /**
     * 不加括号连写的“且”：{@code {"and": [<子结点>, ...]}}（至少 2 项）。
     */
    record AndExpr(List<ExprNode> operands) implements ExprNode {
        public AndExpr {
            Objects.requireNonNull(operands, "operands");
            if (operands.size() < 2) {
                throw new IllegalArgumentException("AndExpr 至少包含 2 个子结点");
            }
            operands = List.copyOf(operands);
        }
    }

    /**
     * 不加括号连写的“或”：{@code {"or": [<子结点>, ...]}}（至少 2 项）。
     */
    record OrExpr(List<ExprNode> operands) implements ExprNode {
        public OrExpr {
            Objects.requireNonNull(operands, "operands");
            if (operands.size() < 2) {
                throw new IllegalArgumentException("OrExpr 至少包含 2 个子结点");
            }
            operands = List.copyOf(operands);
        }
    }

    /**
     * 括号分组（原样保留）：{@code {"group": <子结点>}}。
     */
    record GroupExpr(ExprNode inner) implements ExprNode {
        public GroupExpr {
            Objects.requireNonNull(inner, "inner");
        }
    }
}
