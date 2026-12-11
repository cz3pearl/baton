package me.mzj.baton.lang.cases;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

/**
 * 用例文件格式 baton-cases/1 的内存模型（对应 docs/tests/README.md 第二节）。
 */
public record CaseGroupFile(
        String format,
        String group,
        String title,
        @JsonProperty("spec_version") String specVersion,
        List<CaseMatrixRow> matrix,
        List<CaseItem> cases
) {
    public CaseGroupFile {
        matrix = matrix == null ? List.of() : List.copyOf(matrix);
        cases = cases == null ? List.of() : List.copyOf(cases);
    }

    public record CaseMatrixRow(
            String row,
            String spec,
            String title,
            List<String> cells
    ) {
        public CaseMatrixRow {
            cells = cells == null ? List.of() : List.copyOf(cells);
        }
    }

    public record CaseItem(
            String id,
            String capability,
            List<String> covers,
            String title,
            JsonNode input,
            JsonNode expect
    ) {
        public CaseItem {
            covers = covers == null ? List.of() : List.copyOf(covers);
        }
    }
}
