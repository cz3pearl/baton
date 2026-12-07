package me.mzj.baton.concept;

public record LinkedElement(
        ElementKey key,
        String name,
        ConceptKey childConcept,
        int childVersion
) implements Element {
}
