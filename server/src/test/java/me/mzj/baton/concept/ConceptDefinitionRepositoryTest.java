package me.mzj.baton.concept;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@Transactional
class ConceptDefinitionRepositoryTest {

    @Autowired
    private ConceptDefinitionRepository repository;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private Flyway flyway;

    @Test
    void loadedCatalogMatchesFixturesValidatesCleanlyAndExpandsExpectedTree() {
        ConceptCatalog loaded = repository.loadCatalog();

        assertThat(loaded).isEqualTo(ConceptFixtures.catalog());
        assertThat(new ConceptValidator().validate(loaded)).isEmpty();
        assertThat(loaded.expandTree(ConceptFixtures.GOAL_KEY))
                .isEqualTo(ConceptFixtures.EXPECTED_GOAL_TREE);
    }

    @Test
    void linkedElementWithoutChildConceptIdIsRejectedByDatabaseCheckConstraint() {
        long goalId = jdbcClient.sql("SELECT id FROM concept_definition WHERE concept_key = 'goal'")
                .query(Long.class)
                .single();

        assertThatThrownBy(() -> jdbcClient.sql("""
                INSERT INTO concept_element
                    (concept_id, sort_order, element_key, name, kind, description, criterion, termination, child_concept_id)
                VALUES
                    (:conceptId, 99, 'broken_link', '空链接', 'LINKED', NULL, NULL, NULL, NULL)
                """)
                .param("conceptId", goalId)
                .update()
        ).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void deletingConceptElementAndReRunningFlywayMigrateDoesNotReInsertDeletedRow() {
        assertThat(countRows("concept_element")).isEqualTo(9L);

        int deleted = jdbcClient.sql("DELETE FROM concept_element WHERE element_key = 'verdict'")
                .update();
        assertThat(deleted).isEqualTo(1);
        assertThat(countRows("concept_element")).isEqualTo(8L);

        MigrateResult migrateResult = flyway.migrate();

        assertThat(migrateResult.migrationsExecuted).isZero();
        assertThat(countRows("concept_element")).isEqualTo(8L);
    }

    @Test
    void flywaySchemaHistoryContainsSuccessfulV1V2AndV3Migrations() {
        record HistoryRow(String version, String type, boolean success) {
        }

        List<HistoryRow> rows = jdbcClient.sql("""
                SELECT version, type, success
                FROM flyway_schema_history
                WHERE version IS NOT NULL
                ORDER BY installed_rank ASC
                """)
                .query((rs, rowNum) -> new HistoryRow(
                        rs.getString("version"),
                        rs.getString("type"),
                        rs.getBoolean("success")
                ))
                .list();

        assertThat(rows).containsExactly(
                new HistoryRow("1", "SQL", true),
                new HistoryRow("2", "SQL", true),
                new HistoryRow("3", "SQL", true)
        );
    }

    private long countRows(String tableName) {
        return jdbcClient.sql("SELECT COUNT(*) FROM " + tableName)
                .query(Long.class)
                .single();
    }
}
