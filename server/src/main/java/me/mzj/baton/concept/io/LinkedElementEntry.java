package me.mzj.baton.concept.io;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import me.mzj.baton.concept.LinkedElement;

@JsonPropertyOrder({"key", "name", "kind", "child"})
public record LinkedElementEntry(
        String key,
        String name,
        String kind,
        ChildConceptRef child
) implements ElementEntry {

    public LinkedElementEntry {
        if (kind == null || kind.isBlank()) {
            kind = KIND_LINKED;
        }
    }

    public static LinkedElementEntry from(LinkedElement element) {
        return new LinkedElementEntry(
                element.key().value(),
                element.name(),
                KIND_LINKED,
                new ChildConceptRef(element.childConcept().value(), element.childVersion())
        );
    }
}
