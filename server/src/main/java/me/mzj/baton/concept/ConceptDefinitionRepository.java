package me.mzj.baton.concept;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ConceptDefinitionRepository {

    private static final String KIND_DESCRIBED = "DESCRIBED";
    private static final String KIND_LINKED = "LINKED";

    private final JdbcClient jdbcClient;

    public ConceptDefinitionRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public ConceptCatalog loadCatalog() {
        List<ConceptRow> conceptRows = jdbcClient.sql("""
                SELECT id, concept_key, name, template
                FROM concept_definition
                ORDER BY id ASC
                """)
                .query((rs, rowNum) -> new ConceptRow(
                        rs.getLong("id"),
                        new ConceptKey(rs.getString("concept_key")),
                        rs.getString("name"),
                        rs.getString("template")
                ))
                .list();

        Map<Long, ConceptRow> conceptsById = new LinkedHashMap<>();
        Map<Long, List<Element>> elementsByConceptId = new LinkedHashMap<>();
        for (ConceptRow row : conceptRows) {
            conceptsById.put(row.id(), row);
            elementsByConceptId.put(row.id(), new ArrayList<>());
        }

        List<ElementRow> elementRows = jdbcClient.sql("""
                SELECT concept_id, element_key, name, kind,
                       description, criterion, termination, child_concept_id
                FROM concept_element
                ORDER BY concept_id ASC, sort_order ASC
                """)
                .query((rs, rowNum) -> new ElementRow(
                        rs.getLong("concept_id"),
                        rs.getString("element_key"),
                        rs.getString("name"),
                        rs.getString("kind"),
                        rs.getString("description"),
                        rs.getString("criterion"),
                        rs.getString("termination"),
                        rs.getObject("child_concept_id", Long.class)
                ))
                .list();

        for (ElementRow row : elementRows) {
            List<Element> targetList = elementsByConceptId.get(row.conceptId());
            if (targetList == null) {
                throw new IllegalStateException("Element references unknown concept_id: " + row.conceptId());
            }
            targetList.add(toDomainElement(row, conceptsById));
        }

        List<ConceptDefinition> definitions = new ArrayList<>(conceptRows.size());
        for (ConceptRow row : conceptRows) {
            definitions.add(new ConceptDefinition(
                    row.key(),
                    row.name(),
                    row.template(),
                    elementsByConceptId.get(row.id())
            ));
        }
        return new ConceptCatalog(definitions);
    }

    private static Element toDomainElement(ElementRow row, Map<Long, ConceptRow> conceptsById) {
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
                if (row.childConceptId() == null) {
                    throw new IllegalStateException("LINKED element missing child_concept_id: " + row.elementKey());
                }
                ConceptRow child = conceptsById.get(row.childConceptId());
                if (child == null) {
                    throw new IllegalStateException(
                            "LINKED element references unknown child_concept_id: " + row.childConceptId());
                }
                yield new LinkedElement(elementKey, row.name(), child.key());
            }
            default -> throw new IllegalStateException("Unsupported concept_element kind: " + row.kind());
        };
    }

    private record ConceptRow(long id, ConceptKey key, String name, String template) {
    }

    private record ElementRow(
            long conceptId,
            String elementKey,
            String name,
            String kind,
            String description,
            String criterion,
            String termination,
            Long childConceptId
    ) {
    }
}
