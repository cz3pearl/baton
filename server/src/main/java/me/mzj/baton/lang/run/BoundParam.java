package me.mzj.baton.lang.run;

import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.model.Quantity;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 依据参数运行时绑定值记录（对齐 {@code reference_unit.py#validate_and_bind_params_layer3}，供 5.1–5.8 全阶段共用）。
 */
public record BoundParam(
        String identifier,
        String name,
        Quantity quantity,
        String type,
        String passingMode,
        List<String> itemIds,
        ValData valData,
        ObjectNode snapshot
) {

    public static final String PASSING_BY_VALUE = "按值";
    public static final String PASSING_BY_REF = "按引用";

    public BoundParam {
        Objects.requireNonNull(identifier, "identifier");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(quantity, "quantity");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(passingMode, "passingMode");
        if (!PASSING_BY_VALUE.equals(passingMode) && !PASSING_BY_REF.equals(passingMode)) {
            throw new IllegalArgumentException("passingMode 必须为 '按值' 或 '按引用': " + passingMode);
        }
        itemIds = itemIds == null ? List.of() : List.copyOf(itemIds);
        if (PASSING_BY_REF.equals(passingMode)) {
            if (quantity != Quantity.LIST || valData != null) {
                throw new IllegalArgumentException("按引用参数必须为列表且不能携带 valData: " + identifier);
            }
        } else {
            Objects.requireNonNull(valData, "按值参数必须携带 valData: " + identifier);
        }
        snapshot = Objects.requireNonNull(snapshot, "snapshot").deepCopy();
    }

    @Override
    public ObjectNode snapshot() {
        return snapshot.deepCopy();
    }

    public static BoundParam byRef(
            String identifier,
            String name,
            String type,
            List<String> itemIds,
            ObjectNode snapshot
    ) {
        return new BoundParam(
                identifier,
                name,
                Quantity.LIST,
                type,
                PASSING_BY_REF,
                itemIds,
                null,
                snapshot
        );
    }

    public static BoundParam byValue(
            String identifier,
            String name,
            Quantity quantity,
            String type,
            ValData valData,
            ObjectNode snapshot
    ) {
        return new BoundParam(
                identifier,
                name,
                quantity,
                type,
                PASSING_BY_VALUE,
                List.of(),
                valData,
                snapshot
        );
    }

    /**
     * 按值绑定参数的结构化内联值或实例引用数据树。
     */
    public sealed interface ValData
            permits ValData.EmptyVal,
                    ValData.LiteralVal,
                    ValData.InstCompVal,
                    ValData.InlineCompVal,
                    ValData.ValListVal,
                    ValData.CompListVal,
                    ValData.RefSingleVal,
                    ValData.RefListVal {

        record EmptyVal(String elemType) implements ValData {
        }

        record LiteralVal(String elemType, String value) implements ValData {
            public LiteralVal {
                Objects.requireNonNull(elemType, "elemType");
                Objects.requireNonNull(value, "value");
            }
        }

        record InstCompVal(String type, String instanceId) implements ValData {
            public InstCompVal {
                Objects.requireNonNull(type, "type");
                Objects.requireNonNull(instanceId, "instanceId");
            }
        }

        record InlineCompVal(String type, Map<String, ValData> fields) implements ValData {
            public InlineCompVal {
                Objects.requireNonNull(type, "type");
                fields = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(fields, "fields")));
            }
        }

        record ValListVal(String elemType, List<String> items) implements ValData {
            public ValListVal {
                Objects.requireNonNull(elemType, "elemType");
                items = List.copyOf(Objects.requireNonNull(items, "items"));
            }
        }

        record CompListVal(String elemType, List<ValData> items) implements ValData {
            public CompListVal {
                Objects.requireNonNull(elemType, "elemType");
                items = List.copyOf(Objects.requireNonNull(items, "items"));
            }
        }

        record RefSingleVal(String refTargetId) implements ValData {
            public RefSingleVal {
                Objects.requireNonNull(refTargetId, "refTargetId");
            }
        }

        record RefListVal(List<String> itemIds) implements ValData {
            public RefListVal {
                itemIds = List.copyOf(Objects.requireNonNull(itemIds, "itemIds"));
            }
        }
    }
}
