package me.mzj.baton.concept;

import java.util.Objects;

public record SubmittedLink(
        ElementKey key,
        String name,
        ConceptKey childConcept,
        Integer childVersion
) implements SubmittedElement {

    public SubmittedLink {
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(childConcept, "childConcept must not be null");
    }
}
