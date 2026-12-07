package me.mzj.baton.concept;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.init.DatabasePopulatorUtils;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@Transactional
class ConceptDefinitionRepositoryTest {

    @Autowired
    private ConceptDefinitionRepository repository;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private DataSource dataSource;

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
    void reExecutingDataSqlKeepsRowCountsUnchanged() {
        long defCountBefore = countRows("concept_definition");
        long elemCountBefore = countRows("concept_element");

        assertThat(defCountBefore).isEqualTo(2L);
        assertThat(elemCountBefore).isEqualTo(9L);

        ResourceDatabasePopulator populator = new ResourceDatabasePopulator();
        populator.setSqlScriptEncoding(StandardCharsets.UTF_8.name());
        populator.addScript(new ClassPathResource("db/data.sql"));
        DatabasePopulatorUtils.execute(populator, dataSource);

        assertThat(countRows("concept_definition")).isEqualTo(defCountBefore);
        assertThat(countRows("concept_element")).isEqualTo(elemCountBefore);
        assertThat(repository.loadCatalog()).isEqualTo(ConceptFixtures.catalog());
    }

    private long countRows(String tableName) {
        return jdbcClient.sql("SELECT COUNT(*) FROM " + tableName)
                .query(Long.class)
                .single();
    }
}
