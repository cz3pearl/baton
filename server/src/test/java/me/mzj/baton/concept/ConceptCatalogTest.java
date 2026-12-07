package me.mzj.baton.concept;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ConceptCatalogTest {

    @Test
    void goalAndEffectDefinitionsRenderSentencesResolveLinkedElementAndExpandTree() {
        ConceptDefinition goal = ConceptFixtures.goalDefinition();
        ConceptDefinition effect = ConceptFixtures.effectDefinition();
        ConceptCatalog catalog = ConceptFixtures.catalog();

        assertThat(catalog.find(ConceptFixtures.GOAL_KEY)).contains(goal);
        assertThat(catalog.find(ConceptFixtures.EFFECT_KEY)).contains(effect);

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
}
