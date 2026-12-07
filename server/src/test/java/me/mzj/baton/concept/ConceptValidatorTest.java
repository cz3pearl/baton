package me.mzj.baton.concept;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ConceptValidatorTest {

    private final ConceptValidator validator = new ConceptValidator();

    @Test
    void unchangedFixturesProduceNoValidationIssues() {
        List<ValidationIssue> issues = validator.validate(ConceptFixtures.catalog());

        assertThat(issues).isEmpty();
    }

    @Test
    void conceptWithoutElementsTriggersOnlyV1() {
        ConceptDefinition emptyConcept = new ConceptDefinition(
                new ConceptKey("empty_concept"),
                "空概念",
                "占位",
                List.of()
        );
        ConceptCatalog catalog = ConceptCatalog.of(
                ConceptFixtures.goalDefinition(),
                ConceptFixtures.effectDefinition(),
                emptyConcept
        );

        List<ValidationIssue> issues = validator.validate(catalog);

        assertThat(issues).hasSize(1);
        ValidationIssue issue = issues.getFirst();
        assertThat(issue.rule()).isEqualTo(ValidationRule.V1);
        assertThat(issue.concept()).isEqualTo(new ConceptKey("empty_concept"));
    }

    @Test
    void extraSlotInTemplateTriggersOnlyV2WithSlotSubject() {
        ConceptDefinition baseGoal = ConceptFixtures.goalDefinition();
        ConceptDefinition modifiedGoal = new ConceptDefinition(
                baseGoal.key(),
                baseGoal.name(),
                baseGoal.template() + "{owner}",
                baseGoal.elements()
        );
        ConceptCatalog catalog = ConceptCatalog.of(modifiedGoal, ConceptFixtures.effectDefinition());

        List<ValidationIssue> issues = validator.validate(catalog);

        assertThat(issues).hasSize(1);
        ValidationIssue issue = issues.getFirst();
        assertThat(issue.rule()).isEqualTo(ValidationRule.V2);
        assertThat(issue.concept()).isEqualTo(ConceptFixtures.GOAL_KEY);
        assertThat(issue.subject()).isEqualTo("owner");
    }

    @Test
    void missingElementSlotInTemplateTriggersOnlyV3WithElementSubject() {
        ConceptDefinition baseGoal = ConceptFixtures.goalDefinition();
        ConceptDefinition modifiedGoal = new ConceptDefinition(
                baseGoal.key(),
                baseGoal.name(),
                baseGoal.template().replace("{resource}", "资源文本"),
                baseGoal.elements()
        );
        ConceptCatalog catalog = ConceptCatalog.of(modifiedGoal, ConceptFixtures.effectDefinition());

        List<ValidationIssue> issues = validator.validate(catalog);

        assertThat(issues).hasSize(1);
        ValidationIssue issue = issues.getFirst();
        assertThat(issue.rule()).isEqualTo(ValidationRule.V3);
        assertThat(issue.concept()).isEqualTo(ConceptFixtures.GOAL_KEY);
        assertThat(issue.subject()).isEqualTo("resource");
    }

    @Test
    void duplicateSlotInTemplateTriggersOnlyV4WithSlotSubject() {
        ConceptDefinition baseGoal = ConceptFixtures.goalDefinition();
        ConceptDefinition modifiedGoal = new ConceptDefinition(
                baseGoal.key(),
                baseGoal.name(),
                baseGoal.template().replace("{effect}", "{effect}或{effect}"),
                baseGoal.elements()
        );
        ConceptCatalog catalog = ConceptCatalog.of(modifiedGoal, ConceptFixtures.effectDefinition());

        List<ValidationIssue> issues = validator.validate(catalog);

        assertThat(issues).hasSize(1);
        ValidationIssue issue = issues.getFirst();
        assertThat(issue.rule()).isEqualTo(ValidationRule.V4);
        assertThat(issue.concept()).isEqualTo(ConceptFixtures.GOAL_KEY);
        assertThat(issue.subject()).isEqualTo("effect");
    }

    @Test
    void renamingBeneficiaryToScenarioTriggersOnlyV5() {
        ConceptDefinition baseGoal = ConceptFixtures.goalDefinition();
        List<Element> modifiedElements = new ArrayList<>(baseGoal.elements());
        DescribedElement beneficiary = (DescribedElement) modifiedElements.getFirst();
        modifiedElements.set(0, new DescribedElement(
                beneficiary.key(),
                "场景",
                beneficiary.description(),
                beneficiary.criterion(),
                beneficiary.termination()
        ));
        ConceptDefinition modifiedGoal = new ConceptDefinition(
                baseGoal.key(),
                baseGoal.name(),
                baseGoal.template(),
                modifiedElements
        );
        ConceptCatalog catalog = ConceptCatalog.of(modifiedGoal, ConceptFixtures.effectDefinition());

        List<ValidationIssue> issues = validator.validate(catalog);

        assertThat(issues).hasSize(1);
        ValidationIssue issue = issues.getFirst();
        assertThat(issue.rule()).isEqualTo(ValidationRule.V5);
        assertThat(issue.concept()).isEqualTo(ConceptFixtures.GOAL_KEY);
    }

    @Test
    void duplicateElementKeyWithinSameConceptTriggersOnlyV5() {
        ConceptDefinition baseGoal = ConceptFixtures.goalDefinition();
        List<Element> modifiedElements = new ArrayList<>(baseGoal.elements());
        modifiedElements.add(new DescribedElement(
                new ElementKey("beneficiary"),
                "次要受益者",
                "间接受益的角色",
                "能指出具体是哪个角色",
                TerminationStatus.LEAF
        ));
        ConceptDefinition modifiedGoal = new ConceptDefinition(
                baseGoal.key(),
                baseGoal.name(),
                baseGoal.template(),
                modifiedElements
        );
        ConceptCatalog catalog = ConceptCatalog.of(modifiedGoal, ConceptFixtures.effectDefinition());

        List<ValidationIssue> issues = validator.validate(catalog);

        assertThat(issues).hasSize(1);
        ValidationIssue issue = issues.getFirst();
        assertThat(issue.rule()).isEqualTo(ValidationRule.V5);
        assertThat(issue.concept()).isEqualTo(ConceptFixtures.GOAL_KEY);
        assertThat(issue.subject()).isEqualTo("beneficiary");
    }

    @Test
    void linkedElementPointingToMissingConceptTriggersOnlyV6WithMissingSubject() {
        ConceptCatalog catalog = catalogWithGoalEffectTarget(new ConceptKey("missing"), 1);

        List<ValidationIssue> issues = validator.validate(catalog);

        assertThat(issues).hasSize(1);
        ValidationIssue issue = issues.getFirst();
        assertThat(issue.rule()).isEqualTo(ValidationRule.V6);
        assertThat(issue.concept()).isEqualTo(ConceptFixtures.GOAL_KEY);
        assertThat(issue.subject()).isEqualTo("missing");
    }

    @Test
    void linkedElementPointingToMissingVersionEffectV9TriggersOnlyV6() {
        ConceptCatalog catalog = catalogWithGoalEffectTarget(ConceptFixtures.EFFECT_KEY, 9);

        List<ValidationIssue> issues = validator.validate(catalog);

        assertThat(issues).hasSize(1);
        ValidationIssue issue = issues.getFirst();
        assertThat(issue.rule()).isEqualTo(ValidationRule.V6);
        assertThat(issue.concept()).isEqualTo(ConceptFixtures.GOAL_KEY);
        assertThat(issue.subject()).isEqualTo("effect");
        assertThat(issue.message()).contains("effect v9");

        assertThatThrownBy(() -> catalog.expandTree(ConceptFixtures.GOAL_KEY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("effect v9");
    }

    @Test
    void cycleBetweenGoalAndEffectTriggersSingleV6Issue() {
        ConceptCatalog cyclicCatalog = cyclicGoalAndEffectCatalog();

        List<ValidationIssue> issues = validator.validate(cyclicCatalog);

        assertThat(issues).hasSize(1);
        ValidationIssue issue = issues.getFirst();
        assertThat(issue.rule()).isEqualTo(ValidationRule.V6);
        assertThat(issue.message()).contains("目标 -> 作用 -> 目标");
    }

    @Test
    void selfLinkedGoalTriggersSingleV6Issue() {
        ConceptCatalog selfCyclicCatalog = catalogWithGoalEffectTarget(ConceptFixtures.GOAL_KEY, 1);

        List<ValidationIssue> issues = validator.validate(selfCyclicCatalog);

        assertThat(issues).hasSize(1);
        ValidationIssue issue = issues.getFirst();
        assertThat(issue.rule()).isEqualTo(ValidationRule.V6);
        assertThat(issue.concept()).isEqualTo(ConceptFixtures.GOAL_KEY);
        assertThat(issue.message()).contains("目标 -> 目标");
    }

    @Test
    void crossVersionPathWhereAV2LinksToBV1AndBV1LinksToAV1TriggersOnlyV6() {
        ConceptKey keyA = new ConceptKey("concept_a");
        ConceptKey keyB = new ConceptKey("concept_b");

        ConceptDefinition aV1 = new ConceptDefinition(
                keyA,
                "概念A",
                "基础{base_item}。",
                List.of(new DescribedElement(
                        new ElementKey("base_item"),
                        "基础项",
                        "概念A的初始要素",
                        "可核验的基础项",
                        TerminationStatus.LEAF
                ))
        );

        ConceptDefinition bV1 = new ConceptDefinition(
                keyB,
                "概念B",
                "基于{ref_a}构建。",
                List.of(new LinkedElement(
                        new ElementKey("ref_a"),
                        "关联A",
                        keyA,
                        1
                ))
        );

        ConceptDefinition aV2 = new ConceptDefinition(
                keyA,
                "概念A",
                "升级为依托{ref_b}实现。",
                List.of(new LinkedElement(
                        new ElementKey("ref_b"),
                        "关联B",
                        keyB,
                        1
                ))
        );

        ConceptCatalog catalog = ConceptCatalog.ofVersions(
                ConceptVersion.of(1, ConceptFixtures.goalDefinition()),
                ConceptVersion.of(1, ConceptFixtures.effectDefinition()),
                ConceptVersion.of(1, aV1),
                ConceptVersion.of(1, bV1),
                ConceptVersion.of(2, "v2 改为链接 B v1", aV2)
        );

        List<ValidationIssue> issues = validator.validate(catalog);

        assertThat(issues).hasSize(1);
        ValidationIssue issue = issues.getFirst();
        assertThat(issue.rule()).isEqualTo(ValidationRule.V6);
        assertThat(issue.concept()).isEqualTo(keyA);
        assertThat(issue.message())
                .contains("概念A -> 概念B -> 概念A")
                .contains("concept_a v2 -> concept_b v1 -> concept_a v1");

        // A v1 与 B v1 各自展开不构成环，从 A 最新版（v2）展开则因同路径概念 A 重复出现而报错
        assertThat(catalog.expandTree(keyA, 1)).isEqualTo("概念A\n  基础项");
        assertThat(catalog.expandTree(keyB, 1)).isEqualTo("概念B\n  关联A\n    基础项");
        assertThatThrownBy(() -> catalog.expandTree(keyA))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("概念A -> 概念B -> 概念A")
                .hasMessageContaining("concept_a v2 -> concept_b v1 -> concept_a v1");
    }

    @Test
    void expandTreeOnCyclicOrMissingTargetThrowsIllegalStateExceptionWithReason() {
        ConceptCatalog cyclicCatalog = cyclicGoalAndEffectCatalog();

        assertThatThrownBy(() -> cyclicCatalog.expandTree(ConceptFixtures.GOAL_KEY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("目标 -> 作用 -> 目标")
                .hasMessageContaining("goal -> effect -> goal");

        ConceptCatalog missingTargetCatalog = catalogWithGoalEffectTarget(new ConceptKey("missing"), 1);
        assertThatThrownBy(() -> missingTargetCatalog.expandTree(ConceptFixtures.GOAL_KEY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing v1");
    }

    private static ConceptCatalog catalogWithGoalEffectTarget(ConceptKey newTarget, int targetVersion) {
        ConceptDefinition baseGoal = ConceptFixtures.goalDefinition();
        List<Element> modifiedElements = baseGoal.elements().stream()
                .map(el -> el.key().equals(new ElementKey("effect"))
                        ? new LinkedElement(el.key(), el.name(), newTarget, targetVersion)
                        : el)
                .toList();
        ConceptDefinition modifiedGoal = new ConceptDefinition(
                baseGoal.key(),
                baseGoal.name(),
                baseGoal.template(),
                modifiedElements
        );
        return ConceptCatalog.of(modifiedGoal, ConceptFixtures.effectDefinition());
    }

    private static ConceptCatalog cyclicGoalAndEffectCatalog() {
        ConceptDefinition baseEffect = ConceptFixtures.effectDefinition();
        List<Element> modifiedElements = new ArrayList<>(baseEffect.elements());
        modifiedElements.add(new LinkedElement(
                new ElementKey("back_to_goal"),
                "关联目标",
                ConceptFixtures.GOAL_KEY,
                1
        ));
        ConceptDefinition modifiedEffect = new ConceptDefinition(
                baseEffect.key(),
                baseEffect.name(),
                "从{current_state}到{expected_state}的可观察变化（服务于{back_to_goal}）。",
                modifiedElements
        );
        return ConceptCatalog.of(ConceptFixtures.goalDefinition(), modifiedEffect);
    }
}
