package me.mzj.baton.concept;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ConceptCatalogTest {

    @Test
    void goalAndEffectDefinitionsRenderSentencesResolveLinkedElementAndExpandTree() {
        ConceptDefinition goal = ConceptFixtures.goalDefinition();
        ConceptDefinition effect = ConceptFixtures.effectDefinition();
        ConceptCatalog catalog = ConceptFixtures.catalog();

        assertThat(catalog.find(ConceptFixtures.GOAL_KEY)).contains(goal);
        assertThat(catalog.find(ConceptFixtures.GOAL_KEY, 1)).contains(goal);
        assertThat(catalog.find(ConceptFixtures.EFFECT_KEY)).contains(effect);
        assertThat(catalog.find(ConceptFixtures.EFFECT_KEY, 1)).contains(effect);

        assertThat(catalog.renderSentence(ConceptFixtures.GOAL_KEY))
                .isEqualTo("受益者在某场景下产生某种作用；在限制和资源之内，通过某个方案实现，并且能判定是否达成。");
        assertThat(catalog.renderSentence(ConceptFixtures.EFFECT_KEY))
                .isEqualTo("从现状到期望的可观察变化。");

        Element goalEffectElement = goal.findElement(new ElementKey("effect")).orElseThrow();
        assertThat(catalog.descriptionOf(goalEffectElement))
                .isEqualTo("从现状到期望的可观察变化。");
        assertThat(catalog.criterionOf(goalEffectElement))
                .isEqualTo("下一层「作用」的各个要素都写清楚");

        Element beneficiaryElement = goal.findElement(new ElementKey("beneficiary")).orElseThrow();
        assertThat(catalog.descriptionOf(beneficiaryElement))
                .isEqualTo("作用落在其身上的角色");
        assertThat(catalog.criterionOf(beneficiaryElement))
                .isEqualTo("能指出具体是哪个角色");

        assertThat(catalog.expandTree(ConceptFixtures.GOAL_KEY))
                .isEqualTo(ConceptFixtures.EXPECTED_GOAL_TREE);
    }

    @Test
    void linkedElementResolvesItsRecordedVersionEvenWhenNewerChildVersionExists() {
        ConceptDefinition goalV1 = ConceptFixtures.goalDefinition();
        ConceptDefinition effectV1 = ConceptFixtures.effectDefinition();

        List<Element> effectV2Elements = new ArrayList<>(effectV1.elements());
        effectV2Elements.add(new DescribedElement(
                new ElementKey("window"),
                "观察窗口",
                "变化显现的时间窗口",
                "写明具体观测截止时点",
                TerminationStatus.LEAF
        ));
        ConceptDefinition effectV2 = new ConceptDefinition(
                ConceptFixtures.EFFECT_KEY,
                "作用",
                "在{window}内从{current_state}到{expected_state}的可观察变化。",
                effectV2Elements
        );

        ConceptCatalog catalog = ConceptCatalog.ofVersions(
                ConceptVersion.of(1, goalV1),
                ConceptVersion.of(1, effectV1),
                ConceptVersion.of(2, "补充观察窗口要素", effectV2)
        );

        assertThat(catalog.findLatest(ConceptFixtures.EFFECT_KEY)).contains(effectV2);
        assertThat(catalog.find(ConceptFixtures.EFFECT_KEY, 1)).contains(effectV1);
        assertThat(catalog.find(ConceptFixtures.EFFECT_KEY, 2)).contains(effectV2);

        // goal v1 的要素“作用”固定指向 effect v1，不受 effect v2 影响
        Element goalV1EffectLink = goalV1.findElement(new ElementKey("effect")).orElseThrow();
        assertThat(catalog.descriptionOf(goalV1EffectLink))
                .isEqualTo("从现状到期望的可观察变化。");
        assertThat(catalog.expandTree(ConceptFixtures.GOAL_KEY))
                .isEqualTo(ConceptFixtures.EXPECTED_GOAL_TREE);
    }
}
