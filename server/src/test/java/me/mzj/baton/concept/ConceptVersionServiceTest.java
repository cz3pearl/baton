package me.mzj.baton.concept;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import me.mzj.baton.concept.ConceptVersionService.ConceptSubmitOutcome;
import me.mzj.baton.concept.ConceptVersionService.ElementDiff;
import me.mzj.baton.concept.ConceptVersionService.FieldChange;
import me.mzj.baton.concept.ConceptVersionService.IssueType;
import me.mzj.baton.concept.ConceptVersionService.SubmitIssue;
import me.mzj.baton.concept.ConceptVersionService.SubmitResult;
import me.mzj.baton.concept.ConceptVersionService.VersionAction;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@Transactional
class ConceptVersionServiceTest {

    private static final ConceptKey SCENARIO_KEY = new ConceptKey("scenario");

    @Autowired
    private ConceptVersionService versionService;

    @Autowired
    private ConceptDefinitionRepository repository;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void submittingModifiedEffectGeneratesV2WhileGoalRemainsLinkedToEffectV1() {
        ConceptSubmission effectSub = modifiedEffectSubmission("细化现状判据为可核查观测记录");

        SubmitResult result = versionService.submit(List.of(effectSub), false);

        assertThat(result.succeeded()).isTrue();
        assertThat(result.issues()).isEmpty();
        assertThat(result.outcomes()).hasSize(1);

        ConceptSubmitOutcome outcome = result.outcomes().getFirst();
        assertThat(outcome.concept()).isEqualTo(ConceptFixtures.EFFECT_KEY);
        assertThat(outcome.action()).isEqualTo(VersionAction.UPDATED);
        assertThat(outcome.versionNo()).isEqualTo(2);
        assertThat(outcome.summary()).isEqualTo("生成 v2");
        assertThat(outcome.elementDiff().added()).isEmpty();
        assertThat(outcome.elementDiff().removed()).isEmpty();
        assertThat(outcome.elementDiff().modified()).containsExactly(
                entry(
                        new ElementKey("current_state"),
                        List.of(new FieldChange(
                                "criterion",
                                "只写事实，不带评价词",
                                "只写可核查事实与基线数据，不带评价词"
                        ))
                )
        );

        List<ConceptVersion> effectVersions = repository.listVersions(ConceptFixtures.EFFECT_KEY);
        assertThat(effectVersions).extracting(ConceptVersion::versionNo).containsExactly(1, 2);
        assertThat(effectVersions.get(1).changeNote()).isEqualTo("细化现状判据为可核查观测记录");
        DescribedElement updatedCurrentState = (DescribedElement) effectVersions.get(1)
                .content()
                .findElement(new ElementKey("current_state"))
                .orElseThrow();
        assertThat(updatedCurrentState.criterion()).isEqualTo("只写可核查事实与基线数据，不带评价词");

        List<ConceptVersion> goalVersions = repository.listVersions(ConceptFixtures.GOAL_KEY);
        assertThat(goalVersions).hasSize(1);
        LinkedElement goalEffectLink = (LinkedElement) goalVersions.getFirst()
                .content()
                .findElement(new ElementKey("effect"))
                .orElseThrow();
        assertThat(goalEffectLink.childConcept()).isEqualTo(ConceptFixtures.EFFECT_KEY);
        assertThat(goalEffectLink.childVersion()).isEqualTo(1);
    }

    @Test
    void submittingModifiedEffectAndGoalWithoutLinkVersionGeneratesBothV2AndLinksGoalV2ToEffectV2() {
        ConceptSubmission effectSub = modifiedEffectSubmission("细化现状判据");
        ConceptSubmission goalSub = goalSubmissionWithEffectVersion(null, "同步升级作用链接至新版");

        // Submit with parent (goal) listed before child (effect) to also verify order independence
        SubmitResult result = versionService.submit(List.of(goalSub, effectSub), false);

        assertThat(result.succeeded()).isTrue();
        assertThat(result.outcomes()).hasSize(2);

        ConceptSubmitOutcome goalOutcome = result.outcomes().get(0);
        assertThat(goalOutcome.concept()).isEqualTo(ConceptFixtures.GOAL_KEY);
        assertThat(goalOutcome.action()).isEqualTo(VersionAction.UPDATED);
        assertThat(goalOutcome.versionNo()).isEqualTo(2);
        assertThat(goalOutcome.summary()).isEqualTo("生成 v2");
        assertThat(goalOutcome.elementDiff().modified()).containsExactly(
                entry(
                        new ElementKey("effect"),
                        List.of(new FieldChange("childVersion", "1", "2"))
                )
        );

        ConceptSubmitOutcome effectOutcome = result.outcomes().get(1);
        assertThat(effectOutcome.concept()).isEqualTo(ConceptFixtures.EFFECT_KEY);
        assertThat(effectOutcome.action()).isEqualTo(VersionAction.UPDATED);
        assertThat(effectOutcome.versionNo()).isEqualTo(2);

        ConceptVersion goalV2 = repository.findVersion(ConceptFixtures.GOAL_KEY, 2).orElseThrow();
        LinkedElement effectLinkInV2 = (LinkedElement) goalV2.content()
                .findElement(new ElementKey("effect"))
                .orElseThrow();
        assertThat(effectLinkInV2.childConcept()).isEqualTo(ConceptFixtures.EFFECT_KEY);
        assertThat(effectLinkInV2.childVersion()).isEqualTo(2);

        // Old goal v1 remains untouched and still points to effect v1
        ConceptVersion goalV1 = repository.findVersion(ConceptFixtures.GOAL_KEY, 1).orElseThrow();
        LinkedElement effectLinkInV1 = (LinkedElement) goalV1.content()
                .findElement(new ElementKey("effect"))
                .orElseThrow();
        assertThat(effectLinkInV1.childVersion()).isEqualTo(1);
    }

    @Test
    void creatingNewScenarioAndLinkingGoalScenarioInSameBatchGeneratesScenarioV1AndGoalV2() {
        ConceptSubmission scenarioSub = new ConceptSubmission(
                SCENARIO_KEY,
                "场景",
                null,
                null,
                "在{trigger}出现时执行{activity}。",
                List.of(
                        new DescribedElement(
                                new ElementKey("trigger"),
                                "触发条件",
                                "引发行动的外部或内部情势",
                                "能观察到触发时机",
                                TerminationStatus.LEAF
                        ),
                        new DescribedElement(
                                new ElementKey("activity"),
                                "活动",
                                "角色在该情境下做的具体事情",
                                "能重现操作过程",
                                TerminationStatus.LEAF
                        )
                )
        );

        ConceptDefinition baseGoal = ConceptFixtures.goalDefinition();
        List<SubmittedElement> updatedGoalElements = new ArrayList<>();
        for (Element elem : baseGoal.elements()) {
            if (elem.key().equals(new ElementKey("scenario"))) {
                updatedGoalElements.add(new SubmittedLink(
                        new ElementKey("scenario"),
                        "场景",
                        SCENARIO_KEY,
                        null
                ));
            } else {
                updatedGoalElements.add(toSubmittedElement(elem));
            }
        }
        ConceptSubmission goalSub = new ConceptSubmission(
                ConceptFixtures.GOAL_KEY,
                baseGoal.name(),
                1,
                "将场景拆分为独立下层概念并建立链接",
                baseGoal.template(),
                updatedGoalElements
        );

        SubmitResult result = versionService.submit(List.of(goalSub, scenarioSub), false);

        assertThat(result.succeeded()).isTrue();
        assertThat(result.outcomes()).hasSize(2);

        ConceptSubmitOutcome goalOutcome = result.outcomes().get(0);
        assertThat(goalOutcome.action()).isEqualTo(VersionAction.UPDATED);
        assertThat(goalOutcome.versionNo()).isEqualTo(2);
        assertThat(goalOutcome.summary()).isEqualTo("生成 v2");
        assertThat(goalOutcome.elementDiff().modified()).containsExactly(
                entry(
                        new ElementKey("scenario"),
                        List.of(
                                new FieldChange("kind", "DESCRIBED", "LINKED"),
                                new FieldChange("description", "作用发生的情境：在什么情况下、做什么事", null),
                                new FieldChange("criterion", "能重现", null),
                                new FieldChange("termination", "SPLIT", null),
                                new FieldChange("childConcept", null, "scenario"),
                                new FieldChange("childVersion", null, "1")
                        )
                )
        );

        ConceptSubmitOutcome scenarioOutcome = result.outcomes().get(1);
        assertThat(scenarioOutcome.action()).isEqualTo(VersionAction.CREATED);
        assertThat(scenarioOutcome.versionNo()).isEqualTo(1);
        assertThat(scenarioOutcome.summary()).isEqualTo("新建 v1");
        assertThat(scenarioOutcome.elementDiff().added()).containsExactly(
                new ElementKey("trigger"),
                new ElementKey("activity")
        );
        assertThat(scenarioOutcome.elementDiff().removed()).isEmpty();
        assertThat(scenarioOutcome.elementDiff().modified()).isEmpty();

        ConceptVersion scenarioV1 = repository.findVersion(SCENARIO_KEY, 1).orElseThrow();
        assertThat(scenarioV1.changeNote()).isNull();
        assertThat(scenarioV1.content().name()).isEqualTo("场景");

        ConceptVersion goalV2 = repository.findVersion(ConceptFixtures.GOAL_KEY, 2).orElseThrow();
        LinkedElement scenarioLink = (LinkedElement) goalV2.content()
                .findElement(new ElementKey("scenario"))
                .orElseThrow();
        assertThat(scenarioLink.childConcept()).isEqualTo(SCENARIO_KEY);
        assertThat(scenarioLink.childVersion()).isEqualTo(1);

        ConceptCatalog catalog = repository.loadCatalog();
        assertThat(new ConceptValidator().validate(catalog)).isEmpty();
        assertThat(catalog.expandTree(ConceptFixtures.GOAL_KEY)).contains("  场景\n    触发条件\n    活动");
    }

    @Test
    void identicalContentMarksUnchangedAndDoesNotCreateNewVersion() {
        ConceptSubmission unchangedEffect = toUnchangedSubmission(ConceptFixtures.effectDefinition(), 1);
        ConceptSubmission unchangedGoalWithNullLinkVersion = goalSubmissionWithEffectVersion(null, null);

        long versionRowsBefore = countRows("concept_version");
        long elementRowsBefore = countRows("concept_element");

        SubmitResult result = versionService.submit(
                List.of(unchangedGoalWithNullLinkVersion, unchangedEffect),
                false
        );

        assertThat(result.succeeded()).isTrue();
        assertThat(result.outcomes()).containsExactly(
                new ConceptSubmitOutcome(
                        ConceptFixtures.GOAL_KEY,
                        VersionAction.UNCHANGED,
                        1,
                        "无变化",
                        ElementDiff.empty()
                ),
                new ConceptSubmitOutcome(
                        ConceptFixtures.EFFECT_KEY,
                        VersionAction.UNCHANGED,
                        1,
                        "无变化",
                        ElementDiff.empty()
                )
        );

        assertThat(countRows("concept_version")).isEqualTo(versionRowsBefore);
        assertThat(countRows("concept_element")).isEqualTo(elementRowsBefore);
        assertThat(repository.listVersions(ConceptFixtures.EFFECT_KEY)).hasSize(1);
        assertThat(repository.listVersions(ConceptFixtures.GOAL_KEY)).hasSize(1);
    }

    @Test
    void reorderingElementsOnlyCountsAsChangeAndGeneratesNewVersion() {
        ConceptDefinition baseEffect = ConceptFixtures.effectDefinition();
        List<SubmittedElement> reversedElements = List.of(
                toSubmittedElement(baseEffect.elements().get(1)),
                toSubmittedElement(baseEffect.elements().get(0))
        );
        ConceptSubmission reorderedSub = new ConceptSubmission(
                ConceptFixtures.EFFECT_KEY,
                baseEffect.name(),
                1,
                "调整期望与现状的要素展示顺序",
                baseEffect.template(),
                reversedElements
        );

        SubmitResult result = versionService.submit(List.of(reorderedSub), false);

        assertThat(result.succeeded()).isTrue();
        ConceptSubmitOutcome outcome = result.outcomes().getFirst();
        assertThat(outcome.action()).isEqualTo(VersionAction.UPDATED);
        assertThat(outcome.versionNo()).isEqualTo(2);
        assertThat(outcome.summary()).isEqualTo("生成 v2");

        ConceptVersion effectV2 = repository.findVersion(ConceptFixtures.EFFECT_KEY, 2).orElseThrow();
        assertThat(effectV2.content().elements())
                .extracting(Element::key)
                .containsExactly(new ElementKey("expected_state"), new ElementKey("current_state"));
    }

    @Test
    void addingAndRemovingElementsReportsAddedAndRemovedKeysAccurately() {
        ConceptDefinition baseEffect = ConceptFixtures.effectDefinition();
        ConceptSubmission sub = new ConceptSubmission(
                ConceptFixtures.EFFECT_KEY,
                baseEffect.name(),
                1,
                "用变化幅度替代期望要素",
                "从{current_state}发生{delta}的可观察变化。",
                List.of(
                        toSubmittedElement(baseEffect.elements().get(0)),
                        new DescribedElement(
                                new ElementKey("delta"),
                                "变化幅度",
                                "相对起点的增减量",
                                "能给出明确量纲",
                                TerminationStatus.LEAF
                        )
                )
        );

        SubmitResult result = versionService.submit(List.of(sub), false);

        assertThat(result.succeeded()).isTrue();
        ElementDiff diff = result.outcomes().getFirst().elementDiff();
        assertThat(diff.added()).containsExactly(new ElementKey("delta"));
        assertThat(diff.removed()).containsExactly(new ElementKey("expected_state"));
        assertThat(diff.modified()).isEmpty();
    }

    @Test
    void staleBaseVersionNoIsRejectedAsConflictAndWritesNothing() {
        // Advance effect to v2 first
        assertThat(versionService.submit(
                List.of(modifiedEffectSubmission("先升到v2")),
                false
        ).succeeded()).isTrue();

        long versionRowsAfterV2 = countRows("concept_version");

        // Now submit based on stale v1 alongside a valid goal modification
        ConceptSubmission staleEffect = modifiedEffectSubmission("基于过期v1继续修改");
        ConceptSubmission validGoal = goalSubmissionWithEffectVersion(2, "升级链接至v2");

        SubmitResult result = versionService.submit(List.of(validGoal, staleEffect), false);

        assertThat(result.succeeded()).isFalse();
        assertThat(result.outcomes()).isEmpty();
        assertThat(result.issues()).hasSize(1);
        SubmitIssue issue = result.issues().getFirst();
        assertThat(issue.type()).isEqualTo(IssueType.CONFLICT);
        assertThat(issue.type().label()).isEqualTo("冲突");
        assertThat(issue.concept()).isEqualTo(ConceptFixtures.EFFECT_KEY);

        assertThat(countRows("concept_version")).isEqualTo(versionRowsAfterV2);
        assertThat(repository.listVersions(ConceptFixtures.GOAL_KEY)).hasSize(1);
        assertThat(repository.listVersions(ConceptFixtures.EFFECT_KEY)).hasSize(2);
    }

    @Test
    void missingTemplateSlotRejectsWholeBatchWithValidationRuleV3() {
        ConceptDefinition baseEffect = ConceptFixtures.effectDefinition();
        ConceptSubmission brokenTemplateSub = new ConceptSubmission(
                ConceptFixtures.EFFECT_KEY,
                baseEffect.name(),
                1,
                "误删了期望槽位",
                "只有{current_state}的变化。",
                baseEffect.elements().stream().map(ConceptVersionServiceTest::toSubmittedElement).toList()
        );

        SubmitResult result = versionService.submit(List.of(brokenTemplateSub), false);

        assertThat(result.succeeded()).isFalse();
        assertThat(result.issues()).hasSize(1);
        SubmitIssue issue = result.issues().getFirst();
        assertThat(issue.type()).isEqualTo(IssueType.VALIDATION);
        assertThat(issue.type().label()).isEqualTo("校验");
        assertThat(issue.rule()).isEqualTo(ValidationRule.V3);
        assertThat(issue.concept()).isEqualTo(ConceptFixtures.EFFECT_KEY);
        assertThat(repository.listVersions(ConceptFixtures.EFFECT_KEY)).hasSize(1);
    }

    @Test
    void changedExistingConceptWithoutChangeNoteIsRejected() {
        ConceptSubmission missingNoteSub = modifiedEffectSubmission("   ");

        SubmitResult result = versionService.submit(List.of(missingNoteSub), false);

        assertThat(result.succeeded()).isFalse();
        assertThat(result.issues()).hasSize(1);
        SubmitIssue issue = result.issues().getFirst();
        assertThat(issue.type()).isEqualTo(IssueType.MISSING_CHANGE_NOTE);
        assertThat(issue.type().label()).isEqualTo("缺少变更说明");
        assertThat(issue.concept()).isEqualTo(ConceptFixtures.EFFECT_KEY);
        assertThat(repository.listVersions(ConceptFixtures.EFFECT_KEY)).hasSize(1);
    }

    @Test
    void linkWithoutVersionWhoseTargetIsNotInBatchIsRejected() {
        ConceptSubmission goalWithDanglingBatchLink = goalSubmissionWithEffectVersion(null, "漏提effect概念");

        SubmitResult result = versionService.submit(List.of(goalWithDanglingBatchLink), false);

        assertThat(result.succeeded()).isFalse();
        assertThat(result.issues()).hasSize(1);
        SubmitIssue issue = result.issues().getFirst();
        assertThat(issue.type()).isEqualTo(IssueType.LINK);
        assertThat(issue.type().label()).isEqualTo("链接");
        assertThat(issue.concept()).isEqualTo(ConceptFixtures.GOAL_KEY);
        assertThat(repository.listVersions(ConceptFixtures.GOAL_KEY)).hasSize(1);

        // Explicit non-existent version is also rejected with LINK issue
        ConceptSubmission goalWithNonexistentVersion = goalSubmissionWithEffectVersion(99, "指向不存在的v99");
        SubmitResult badVerResult = versionService.submit(List.of(goalWithNonexistentVersion), false);
        assertThat(badVerResult.succeeded()).isFalse();
        assertThat(badVerResult.issues()).singleElement().satisfies(i -> {
            assertThat(i.type()).isEqualTo(IssueType.LINK);
            assertThat(i.concept()).isEqualTo(ConceptFixtures.GOAL_KEY);
        });
    }

    @Test
    void renamingExistingConceptOrReusingExistingNameForNewConceptIsRejected() {
        ConceptDefinition baseEffect = ConceptFixtures.effectDefinition();
        ConceptSubmission renamedEffect = new ConceptSubmission(
                ConceptFixtures.EFFECT_KEY,
                "改名后的作用",
                1,
                "尝试改名",
                baseEffect.template(),
                baseEffect.elements().stream().map(ConceptVersionServiceTest::toSubmittedElement).toList()
        );

        SubmitResult renameResult = versionService.submit(List.of(renamedEffect), false);

        assertThat(renameResult.succeeded()).isFalse();
        assertThat(renameResult.issues()).hasSize(1);
        assertThat(renameResult.issues().getFirst().type()).isEqualTo(IssueType.NAME);
        assertThat(renameResult.issues().getFirst().type().label()).isEqualTo("名称");
        assertThat(renameResult.issues().getFirst().concept()).isEqualTo(ConceptFixtures.EFFECT_KEY);
        assertThat(repository.listVersions(ConceptFixtures.EFFECT_KEY)).hasSize(1);

        ConceptSubmission duplicateNameNewConcept = new ConceptSubmission(
                new ConceptKey("another_goal"),
                "目标",
                null,
                null,
                "重复名称{item}。",
                List.of(new DescribedElement(
                        new ElementKey("item"),
                        "事项",
                        "具体事项",
                        "可辨识",
                        TerminationStatus.LEAF
                ))
        );
        SubmitResult dupNameResult = versionService.submit(List.of(duplicateNameNewConcept), false);
        assertThat(dupNameResult.succeeded()).isFalse();
        assertThat(dupNameResult.issues()).singleElement().satisfies(i -> {
            assertThat(i.type()).isEqualTo(IssueType.NAME);
            assertThat(i.concept()).isEqualTo(new ConceptKey("another_goal"));
        });
    }

    @Test
    void dryRunReturnsIdenticalResultToRealWriteWithoutMutatingDatabase() {
        List<ConceptSubmission> batch = List.of(
                modifiedEffectSubmission("更新现状判据"),
                goalSubmissionWithEffectVersion(null, "同步跟随effect新版本")
        );

        long conceptsBefore = countRows("concept_definition");
        long versionsBefore = countRows("concept_version");
        long elementsBefore = countRows("concept_element");

        SubmitResult dryRunResult = versionService.submit(batch, true);

        assertThat(dryRunResult.succeeded()).isTrue();
        assertThat(countRows("concept_definition")).isEqualTo(conceptsBefore);
        assertThat(countRows("concept_version")).isEqualTo(versionsBefore);
        assertThat(countRows("concept_element")).isEqualTo(elementsBefore);

        SubmitResult realWriteResult = versionService.submit(batch, false);

        assertThat(dryRunResult).isEqualTo(realWriteResult);
        assertThat(countRows("concept_version")).isEqualTo(versionsBefore + 2);
    }

    @Test
    void failureInSecondConceptWritesNothingForFirstConceptAndConcurrentWriteConflictRollsBackWholeBatch() {
        ConceptSubmission validFirst = modifiedEffectSubmission("第一项合法变更");
        ConceptSubmission invalidSecond = goalSubmissionWithEffectVersion(99, "第二项链接版本不存在");

        SubmitResult checkFailResult = versionService.submit(List.of(validFirst, invalidSecond), false);

        assertThat(checkFailResult.succeeded()).isFalse();
        assertThat(checkFailResult.issues()).singleElement()
                .extracting(SubmitIssue::type, SubmitIssue::concept)
                .containsExactly(IssueType.LINK, ConceptFixtures.GOAL_KEY);
        assertThat(repository.listVersions(ConceptFixtures.EFFECT_KEY)).hasSize(1);
        assertThat(repository.listVersions(ConceptFixtures.GOAL_KEY)).hasSize(1);

        // Also simulate a concurrent (concept_id, version_no) unique constraint collision right when writing the 2nd concept
        AtomicBoolean injectedRaceRow = new AtomicBoolean(false);
        ConceptDefinitionRepository racingRepo = new ConceptDefinitionRepository(jdbcClient) {
            @Override
            public long insertVersion(long conceptId, int versionNo, String template, String changeNote) {
                long goalConceptId = findConceptId("goal");
                if (conceptId == goalConceptId && injectedRaceRow.compareAndSet(false, true)) {
                    // Simulate another transaction having just inserted goal v2 right before this insert
                    super.insertVersion(goalConceptId, versionNo, template, "他人抢先保存的v2");
                }
                return super.insertVersion(conceptId, versionNo, template, changeNote);
            }
        };
        ConceptVersionService racingService = new ConceptVersionService(racingRepo, transactionManager);

        ConceptSubmission validSecond = goalSubmissionWithEffectVersion(null, "同步升级至effect v2");
        SubmitResult raceResult = racingService.submit(List.of(validFirst, validSecond), false);

        assertThat(raceResult.succeeded()).isFalse();
        assertThat(raceResult.issues()).singleElement().satisfies(issue -> {
            assertThat(issue.type()).isEqualTo(IssueType.CONFLICT);
            assertThat(issue.concept()).isEqualTo(ConceptFixtures.GOAL_KEY);
        });
        // First concept (effect v2) and racing insert inside the rolled-back savepoint must all be rolled back!
        assertThat(repository.listVersions(ConceptFixtures.EFFECT_KEY)).hasSize(1);
        assertThat(repository.listVersions(ConceptFixtures.GOAL_KEY)).hasSize(1);
    }

    private static ConceptSubmission modifiedEffectSubmission(String changeNote) {
        ConceptDefinition baseEffect = ConceptFixtures.effectDefinition();
        DescribedElement oldCurrent = (DescribedElement) baseEffect.elements().get(0);
        DescribedElement newCurrent = new DescribedElement(
                oldCurrent.key(),
                oldCurrent.name(),
                oldCurrent.description(),
                "只写可核查事实与基线数据，不带评价词",
                oldCurrent.termination()
        );
        return new ConceptSubmission(
                ConceptFixtures.EFFECT_KEY,
                baseEffect.name(),
                1,
                changeNote,
                baseEffect.template(),
                List.of(newCurrent, toSubmittedElement(baseEffect.elements().get(1)))
        );
    }

    private static ConceptSubmission goalSubmissionWithEffectVersion(Integer effectChildVersion, String changeNote) {
        ConceptDefinition baseGoal = ConceptFixtures.goalDefinition();
        List<SubmittedElement> elements = new ArrayList<>(baseGoal.elements().size());
        for (Element elem : baseGoal.elements()) {
            if (elem.key().equals(new ElementKey("effect"))) {
                elements.add(new SubmittedLink(
                        new ElementKey("effect"),
                        "作用",
                        ConceptFixtures.EFFECT_KEY,
                        effectChildVersion
                ));
            } else {
                elements.add(toSubmittedElement(elem));
            }
        }
        return new ConceptSubmission(
                ConceptFixtures.GOAL_KEY,
                baseGoal.name(),
                1,
                changeNote,
                baseGoal.template(),
                elements
        );
    }

    private static ConceptSubmission toUnchangedSubmission(ConceptDefinition def, int baseVersionNo) {
        return new ConceptSubmission(
                def.key(),
                def.name(),
                baseVersionNo,
                null,
                def.template(),
                def.elements().stream().map(ConceptVersionServiceTest::toSubmittedElement).toList()
        );
    }

    private static SubmittedElement toSubmittedElement(Element element) {
        return switch (element) {
            case DescribedElement described -> described;
            case LinkedElement linked -> new SubmittedLink(
                    linked.key(),
                    linked.name(),
                    linked.childConcept(),
                    linked.childVersion()
            );
        };
    }

    private long findConceptId(String conceptKey) {
        return jdbcClient.sql("SELECT id FROM concept_definition WHERE concept_key = :key")
                .param("key", conceptKey)
                .query(Long.class)
                .single();
    }

    private long countRows(String tableName) {
        return jdbcClient.sql("SELECT COUNT(*) FROM " + tableName)
                .query(Long.class)
                .single();
    }
}
