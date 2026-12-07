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
        ConceptCatalog catalog = catalogWithGoalEffectTarget(new ConceptKey("missing"));

        List<ValidationIssue> issues = validator.validate(catalog);

        assertThat(issues).hasSize(1);
        ValidationIssue issue = issues.getFirst();
        assertThat(issue.rule()).isEqualTo(ValidationRule.V6);
        assertThat(issue.concept()).isEqualTo(ConceptFixtures.GOAL_KEY);
        assertThat(issue.subject()).isEqualTo("missing");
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
        ConceptCatalog selfCyclicCatalog = catalogWithGoalEffectTarget(ConceptFixtures.GOAL_KEY);

        List<ValidationIssue> issues = validator.validate(selfCyclicCatalog);

        assertThat(issues).hasSize(1);
        ValidationIssue issue = issues.getFirst();
        assertThat(issue.rule()).isEqualTo(ValidationRule.V6);
        assertThat(issue.concept()).isEqualTo(ConceptFixtures.GOAL_KEY);
        assertThat(issue.message()).contains("目标 -> 目标");
    }

    @Test
    void expandTreeOnCyclicOrMissingTargetThrowsIllegalStateExceptionWithReason() {
        ConceptCatalog cyclicCatalog = cyclicGoalAndEffectCatalog();

        assertThatThrownBy(() -> cyclicCatalog.expandTree(ConceptFixtures.GOAL_KEY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("目标 -> 作用 -> 目标")
                .hasMessageContaining("goal -> effect -> goal");

        ConceptCatalog missingTargetCatalog = catalogWithGoalEffectTarget(new ConceptKey("missing"));
        assertThatThrownBy(() -> missingTargetCatalog.expandTree(ConceptFixtures.GOAL_KEY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing");
    }

    private static ConceptCatalog catalogWithGoalEffectTarget(ConceptKey newTarget) {
        ConceptDefinition baseGoal = ConceptFixtures.goalDefinition();
        List<Element> modifiedElements = baseGoal.elements().stream()
                .map(el -> el.key().equals(new ElementKey("effect"))
                        ? new LinkedElement(el.key(), el.name(), newTarget)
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
                ConceptFixtures.GOAL_KEY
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
