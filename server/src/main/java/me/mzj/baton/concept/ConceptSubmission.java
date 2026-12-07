package me.mzj.baton.concept;

import java.util.List;
import java.util.Objects;

public record ConceptSubmission(
        ConceptKey conceptKey,
        String name,
        Integer baseVersionNo,
        String changeNote,
        String template,
        List<SubmittedElement> elements
) {

    public ConceptSubmission {
        Objects.requireNonNull(conceptKey, "conceptKey must not be null");
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(template, "template must not be null");
        Objects.requireNonNull(elements, "elements must not be null");
        elements = List.copyOf(elements);
    }
}
