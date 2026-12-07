package me.mzj.baton.concept;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ConceptDefinitionRepository {

    private static final String KIND_DESCRIBED = "DESCRIBED";
    private static final String KIND_LINKED = "LINKED";

    private static final String BASE_VERSION_SELECT = """
            SELECT v.id AS version_id,
                   c.concept_key,
                   c.name AS concept_name,
                   v.version_no,
                   v.template,
                   v.change_note,
                   v.created_at
            FROM concept_version v
            INNER JOIN concept_definition c ON c.id = v.concept_id
            """;

    private static final String BASE_ELEMENT_SELECT = """
            SELECT e.version_id,
                   e.element_key,
                   e.name,
                   e.kind,
                   e.description,
                   e.criterion,
                   e.termination,
                   e.child_version_id,
                   cd.concept_key AS child_concept_key,
                   cv.version_no  AS child_version_no
            FROM concept_element e
            LEFT JOIN concept_version cv ON cv.id = e.child_version_id
            LEFT JOIN concept_definition cd ON cd.id = cv.concept_id
            """;

    private final JdbcClient jdbcClient;

    public ConceptDefinitionRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public ConceptCatalog loadCatalog() {
        List<VersionRow> versionRows = jdbcClient.sql(
                        BASE_VERSION_SELECT + " ORDER BY c.id ASC, v.version_no ASC"
                )
                .query(ConceptDefinitionRepository::mapVersionRow)
                .list();

        if (versionRows.isEmpty()) {
            return ConceptCatalog.ofVersions(List.of());
        }

        List<ElementRow> elementRows = jdbcClient.sql(
                        BASE_ELEMENT_SELECT + " ORDER BY e.version_id ASC, e.sort_order ASC"
                )
                .query(ConceptDefinitionRepository::mapElementRow)
                .list();

        return ConceptCatalog.ofVersions(assembleVersions(versionRows, elementRows));
    }

    public List<ConceptVersion> listVersions(ConceptKey conceptKey) {
        List<VersionRow> versionRows = jdbcClient.sql(
                        BASE_VERSION_SELECT
                                + " WHERE c.concept_key = :conceptKey"
                                + " ORDER BY v.version_no ASC"
                )
                .param("conceptKey", conceptKey.value())
                .query(ConceptDefinitionRepository::mapVersionRow)
                .list();

        if (versionRows.isEmpty()) {
            return List.of();
        }

        List<ElementRow> elementRows = jdbcClient.sql(
                        BASE_ELEMENT_SELECT
                                + " INNER JOIN concept_version owner_v ON owner_v.id = e.version_id"
                                + " INNER JOIN concept_definition owner_c ON owner_c.id = owner_v.concept_id"
                                + " WHERE owner_c.concept_key = :conceptKey"
                                + " ORDER BY owner_v.version_no ASC, e.sort_order ASC"
                )
                .param("conceptKey", conceptKey.value())
                .query(ConceptDefinitionRepository::mapElementRow)
                .list();

        return assembleVersions(versionRows, elementRows);
    }

    public Optional<ConceptVersion> findVersion(ConceptKey conceptKey, int versionNo) {
        Optional<VersionRow> versionRowOpt = jdbcClient.sql(
                        BASE_VERSION_SELECT
                                + " WHERE c.concept_key = :conceptKey AND v.version_no = :versionNo"
                )
                .param("conceptKey", conceptKey.value())
                .param("versionNo", versionNo)
                .query(ConceptDefinitionRepository::mapVersionRow)
                .optional();

        if (versionRowOpt.isEmpty()) {
            return Optional.empty();
        }

        VersionRow versionRow = versionRowOpt.get();
        List<ElementRow> elementRows = jdbcClient.sql(
                        BASE_ELEMENT_SELECT
                                + " WHERE e.version_id = :versionId"
                                + " ORDER BY e.sort_order ASC"
                )
                .param("versionId", versionRow.versionId())
                .query(ConceptDefinitionRepository::mapElementRow)
                .list();

        List<ConceptVersion> assembled = assembleVersions(List.of(versionRow), elementRows);
        return Optional.of(assembled.getFirst());
    }

    private static List<ConceptVersion> assembleVersions(
            List<VersionRow> versionRows,
            List<ElementRow> elementRows) {
        Map<Long, List<Element>> elementsByVersionId = new LinkedHashMap<>();
        for (VersionRow row : versionRows) {
            elementsByVersionId.put(row.versionId(), new ArrayList<>());
        }

        for (ElementRow row : elementRows) {
            List<Element> targetList = elementsByVersionId.get(row.versionId());
            if (targetList == null) {
                throw new IllegalStateException("Element references unknown version_id: " + row.versionId());
            }
            targetList.add(toDomainElement(row));
        }

        List<ConceptVersion> result = new ArrayList<>(versionRows.size());
        for (VersionRow row : versionRows) {
            ConceptDefinition content = new ConceptDefinition(
                    row.conceptKey(),
                    row.conceptName(),
                    row.template(),
                    elementsByVersionId.get(row.versionId())
            );
            result.add(new ConceptVersion(
                    row.conceptKey(),
                    row.versionNo(),
                    row.changeNote(),
                    row.createdAt(),
                    content
            ));
        }
        return List.copyOf(result);
    }

    private static Element toDomainElement(ElementRow row) {
        ElementKey elementKey = new ElementKey(row.elementKey());
        return switch (row.kind()) {
            case KIND_DESCRIBED -> new DescribedElement(
                    elementKey,
                    row.name(),
                    row.description(),
                    row.criterion(),
                    TerminationStatus.valueOf(row.termination())
            );
            case KIND_LINKED -> {
                if (row.childVersionId() == null) {
                    throw new IllegalStateException("LINKED element missing child_version_id: " + row.elementKey());
                }
                if (row.childConceptKey() == null || row.childVersionNo() == null) {
                    throw new IllegalStateException(
                            "LINKED element references unknown child_version_id: " + row.childVersionId()
                    );
                }
                yield new LinkedElement(
                        elementKey,
                        row.name(),
                        new ConceptKey(row.childConceptKey()),
                        row.childVersionNo()
                );
            }
            default -> throw new IllegalStateException("Unsupported concept_element kind: " + row.kind());
        };
    }

    private static VersionRow mapVersionRow(ResultSet rs, int rowNum) throws SQLException {
        Timestamp ts = rs.getTimestamp("created_at");
        LocalDateTime createdAt = ts != null ? ts.toLocalDateTime() : null;
        return new VersionRow(
                rs.getLong("version_id"),
                new ConceptKey(rs.getString("concept_key")),
                rs.getString("concept_name"),
                rs.getInt("version_no"),
                rs.getString("template"),
                rs.getString("change_note"),
                createdAt
        );
    }

    private static ElementRow mapElementRow(ResultSet rs, int rowNum) throws SQLException {
        return new ElementRow(
                rs.getLong("version_id"),
                rs.getString("element_key"),
                rs.getString("name"),
                rs.getString("kind"),
                rs.getString("description"),
                rs.getString("criterion"),
                rs.getString("termination"),
                rs.getObject("child_version_id", Long.class),
                rs.getString("child_concept_key"),
                rs.getObject("child_version_no", Integer.class)
        );
    }

    private record VersionRow(
            long versionId,
            ConceptKey conceptKey,
            String conceptName,
            int versionNo,
            String template,
            String changeNote,
            LocalDateTime createdAt
    ) {
    }

    private record ElementRow(
            long versionId,
            String elementKey,
            String name,
            String kind,
            String description,
            String criterion,
            String termination,
            Long childVersionId,
            String childConceptKey,
            Integer childVersionNo
    ) {
    }
}
