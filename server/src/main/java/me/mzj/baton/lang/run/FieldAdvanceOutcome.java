package me.mzj.baton.lang.run;

import me.mzj.baton.lang.inst.FieldStatus;

import java.util.List;
import java.util.Objects;

/**
 * {@link FieldAdvanceDriver} 推进单个已解锁“待处理”字段后的结果记录。
 */
public record FieldAdvanceOutcome(
        String action,
        FieldStatus afterStatus,
        List<String> createdChildInstanceIds
) {

    public FieldAdvanceOutcome {
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(afterStatus, "afterStatus");
        createdChildInstanceIds = createdChildInstanceIds == null
                ? List.of()
                : List.copyOf(createdChildInstanceIds);
    }
}
