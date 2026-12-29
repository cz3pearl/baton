package me.mzj.baton.lang.unit;

import me.mzj.baton.lang.lex.MaterialPosition;

import java.util.Objects;
import java.util.Optional;

/**
 * {@code run_unassigned} 未归属素材片段单行确定性运行态值对象（规范 {@code 五、14}，原则 {@code R1}、{@code R3}、{@code R7}）。
 */
public record UnassignedRowSnapshot(
        String executionId,
        String instanceId,
        int seq,
        int docNo,
        int startPos,
        int endPos,
        String position,
        UnassignedStatus status,
        boolean eliminated,
        String eliminatedByInstanceId,
        String eliminatedByField,
        String reportedProblemId
) {

    public UnassignedRowSnapshot {
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(instanceId, "instanceId");
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(status, "status");
        if (seq < 1) {
            throw new IllegalArgumentException("seq 必须 >= 1: " + seq);
        }
        if (docNo < 1 || startPos < 1 || endPos < startPos) {
            throw new IllegalArgumentException(
                    "非法的未归属素材片段区间: docNo=" + docNo + ", startPos=" + startPos + ", endPos=" + endPos
            );
        }
        String expectedPosition = new MaterialPosition(docNo, startPos, endPos).format();
        if (!expectedPosition.equals(position)) {
            throw new IllegalArgumentException(
                    "position (" + position + ") 与推导片段位置 (" + expectedPosition + ") 不一致"
            );
        }
        if (eliminated != status.eliminatedFlag()) {
            throw new IllegalArgumentException(
                    "eliminated (" + eliminated + ") 与 status (" + status + ") 不一致"
            );
        }
        switch (status) {
            case PENDING -> {
                if (eliminatedByInstanceId != null || eliminatedByField != null || reportedProblemId != null) {
                    throw new IllegalArgumentException("PENDING 状态不得携带消去或上报关联字段");
                }
            }
            case ELIMINATED -> {
                if (eliminatedByInstanceId == null || eliminatedByInstanceId.isBlank()
                        || eliminatedByField == null || eliminatedByField.isBlank()
                        || reportedProblemId != null) {
                    throw new IllegalArgumentException(
                            "ELIMINATED 状态必须同时携带非空 eliminatedByInstanceId、eliminatedByField 且不含 reportedProblemId"
                    );
                }
            }
            case REPORTED -> {
                if (reportedProblemId == null || reportedProblemId.isBlank()
                        || eliminatedByInstanceId != null || eliminatedByField != null) {
                    throw new IllegalArgumentException(
                            "REPORTED 状态必须携带非空 reportedProblemId 且不含消去字段"
                    );
                }
            }
        }
    }

    public static UnassignedRowSnapshot pending(
            String executionId,
            String instanceId,
            int seq,
            int docNo,
            int startPos,
            int endPos
    ) {
        String pos = new MaterialPosition(docNo, startPos, endPos).format();
        return new UnassignedRowSnapshot(
                executionId,
                instanceId,
                seq,
                docNo,
                startPos,
                endPos,
                pos,
                UnassignedStatus.PENDING,
                false,
                null,
                null,
                null
        );
    }

    public static UnassignedRowSnapshot eliminated(
            String executionId,
            String instanceId,
            int seq,
            int docNo,
            int startPos,
            int endPos,
            String eliminatedByInstanceId,
            String eliminatedByField
    ) {
        String pos = new MaterialPosition(docNo, startPos, endPos).format();
        return new UnassignedRowSnapshot(
                executionId,
                instanceId,
                seq,
                docNo,
                startPos,
                endPos,
                pos,
                UnassignedStatus.ELIMINATED,
                true,
                eliminatedByInstanceId,
                eliminatedByField,
                null
        );
    }

    public static UnassignedRowSnapshot reported(
            String executionId,
            String instanceId,
            int seq,
            int docNo,
            int startPos,
            int endPos,
            String reportedProblemId
    ) {
        String pos = new MaterialPosition(docNo, startPos, endPos).format();
        return new UnassignedRowSnapshot(
                executionId,
                instanceId,
                seq,
                docNo,
                startPos,
                endPos,
                pos,
                UnassignedStatus.REPORTED,
                false,
                null,
                null,
                reportedProblemId
        );
    }

    /**
     * {@code run_unassigned.status} 三态枚举（规范 {@code 五、14}）。
     */
    public enum UnassignedStatus {
        PENDING("PENDING", "待汇总", false),
        ELIMINATED("ELIMINATED", "已消去", true),
        REPORTED("REPORTED", "已上报", false);

        private final String code;
        private final String label;
        private final boolean eliminatedFlag;

        UnassignedStatus(String code, String label, boolean eliminatedFlag) {
            this.code = code;
            this.label = label;
            this.eliminatedFlag = eliminatedFlag;
        }

        public String code() {
            return code;
        }

        public String label() {
            return label;
        }

        public boolean eliminatedFlag() {
            return eliminatedFlag;
        }

        public static UnassignedStatus fromCode(String code) {
            if (code == null) {
                throw new IllegalArgumentException("未归属状态码不能为空");
            }
            for (UnassignedStatus item : values()) {
                if (item.code.equals(code)) {
                    return item;
                }
            }
            throw new IllegalArgumentException("未知的未归属状态码: " + code);
        }

        public static UnassignedStatus fromLabel(String label) {
            return tryFromLabel(label)
                    .orElseThrow(() -> new IllegalArgumentException("未知的未归属状态名称: " + label));
        }

        public static Optional<UnassignedStatus> tryFromLabel(String label) {
            if (label == null) {
                return Optional.empty();
            }
            for (UnassignedStatus item : values()) {
                if (item.label.equals(label)) {
                    return Optional.of(item);
                }
            }
            return Optional.empty();
        }
    }
}
