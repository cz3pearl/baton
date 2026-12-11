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
    void listVersionsAndFindVersionReturnMigratedV1WithNullChangeNote() {
        List<ConceptVersion> goalVersions = repository.listVersions(ConceptFixtures.GOAL_KEY);

        assertThat(goalVersions).hasSize(1);
        ConceptVersion goalV1 = goalVersions.getFirst();
        assertThat(goalV1.concept()).isEqualTo(ConceptFixtures.GOAL_KEY);
        assertThat(goalV1.versionNo()).isEqualTo(1);
        assertThat(goalV1.changeNote()).isNull();
        assertThat(goalV1.createdAt()).isNotNull();
        assertThat(goalV1.content()).isEqualTo(ConceptFixtures.goalDefinition());

        assertThat(repository.findVersion(ConceptFixtures.GOAL_KEY, 1)).contains(goalV1);
        assertThat(repository.findVersion(ConceptFixtures.GOAL_KEY, 2)).isEmpty();
        assertThat(repository.findVersion(new ConceptKey("unknown_concept"), 1)).isEmpty();
        assertThat(repository.listVersions(new ConceptKey("unknown_concept"))).isEmpty();
    }

    @Test
    void repositoryLoadsMultipleVersionsOrderedAscendingByVersionNo() {
        long effectId = findConceptId("effect");
        jdbcClient.sql("""
                INSERT INTO concept_version (concept_id, version_no, template, change_note)
                VALUES (:conceptId, 2, '从{current_state}到{expected_state}的显著变化。', '微调措辞')
                """)
                .param("conceptId", effectId)
                .update();
        long effectV2Id = jdbcClient.sql("""
                SELECT id FROM concept_version
                WHERE concept_id = :conceptId AND version_no = 2
                """)
                .param("conceptId", effectId)
                .query(Long.class)
                .single();

        jdbcClient.sql("""
                INSERT INTO concept_element
                    (version_id, sort_order, element_key, name, kind, description, criterion, termination, child_version_id)
                VALUES
                    (:vId, 1, 'current_state', '现状', 'DESCRIBED', '变化的起点', '只写事实，不带评价词', 'UNDECIDED', NULL),
                    (:vId, 2, 'expected_state', '期望', 'DESCRIBED', '变化的终点', '能度量，衡量方式与现状一致', 'UNDECIDED', NULL)
                """)
                .param("vId", effectV2Id)
                .update();

        List<ConceptVersion> effectVersions = repository.listVersions(ConceptFixtures.EFFECT_KEY);
        assertThat(effectVersions).extracting(ConceptVersion::versionNo).containsExactly(1, 2);
        assertThat(effectVersions.get(0).changeNote()).isNull();
        assertThat(effectVersions.get(1).changeNote()).isEqualTo("微调措辞");

        ConceptCatalog catalog = repository.loadCatalog();
        assertThat(catalog.renderSentence(ConceptFixtures.EFFECT_KEY, 1))
                .isEqualTo("从现状到期望的可观察变化。");
        assertThat(catalog.renderSentence(ConceptFixtures.EFFECT_KEY))
                .isEqualTo("从现状到期望的显著变化。");
        assertThat(catalog.expandTree(ConceptFixtures.GOAL_KEY))
                .isEqualTo(ConceptFixtures.EXPECTED_GOAL_TREE);
    }

    @Test
    void duplicateVersionNoForSameConceptIsRejectedByDatabase() {
        long goalId = findConceptId("goal");

        assertThatThrownBy(() -> jdbcClient.sql("""
                INSERT INTO concept_version (concept_id, version_no, template, change_note)
                VALUES (:conceptId, 1, '重复的v1模板', '不应成功')
                """)
                .param("conceptId", goalId)
                .update()
        ).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void linkedElementWithoutChildVersionIdIsRejectedByDatabaseCheckConstraint() {
        long goalV1Id = findVersionId("goal", 1);

        assertThatThrownBy(() -> jdbcClient.sql("""
                INSERT INTO concept_element
                    (version_id, sort_order, element_key, name, kind, description, criterion, termination, child_version_id)
                VALUES
                    (:versionId, 99, 'broken_link', '空链接', 'LINKED', NULL, NULL, NULL, NULL)
                """)
                .param("versionId", goalV1Id)
                .update()
        ).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void elementWithIllegalTerminationValueIsRejectedByDatabaseCheckConstraint() {
        long goalV1Id = findVersionId("goal", 1);

        assertThatThrownBy(() -> jdbcClient.sql("""
                INSERT INTO concept_element
                    (version_id, sort_order, element_key, name, kind, description, criterion, termination, child_version_id)
                VALUES
                    (:versionId, 99, 'bad_term', '非法终止态', 'DESCRIBED', '是什么', '判据', 'INVALID_TERM', NULL)
                """)
                .param("versionId", goalV1Id)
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
    void flywaySchemaHistoryContainsSuccessfulV1ToV4Migrations() {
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

        assertThat(rows).startsWith(
                new HistoryRow("1", "SQL", true),
                new HistoryRow("2", "SQL", true),
                new HistoryRow("3", "SQL", true),
                new HistoryRow("4", "SQL", true)
        );
        assertThat(rows).allMatch(HistoryRow::success);
    }

    private long findConceptId(String conceptKey) {
        return jdbcClient.sql("SELECT id FROM concept_definition WHERE concept_key = :key")
                .param("key", conceptKey)
                .query(Long.class)
                .single();
    }

    private long findVersionId(String conceptKey, int versionNo) {
        return jdbcClient.sql("""
                SELECT v.id
                FROM concept_version v
                INNER JOIN concept_definition c ON c.id = v.concept_id
                WHERE c.concept_key = :key AND v.version_no = :versionNo
                """)
                .param("key", conceptKey)
                .param("versionNo", versionNo)
                .query(Long.class)
                .single();
    }

    private long countRows(String tableName) {
        return jdbcClient.sql("SELECT COUNT(*) FROM " + tableName)
                .query(Long.class)
                .single();
    }
}
