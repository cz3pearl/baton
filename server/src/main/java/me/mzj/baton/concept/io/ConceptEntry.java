package me.mzj.baton.concept.io;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.util.List;

@JsonPropertyOrder({"key", "name", "baseVersion", "changeNote", "template", "renderedSentence", "elements"})
public record ConceptEntry(
        String key,
        String name,
        Integer baseVersion,
        String changeNote,
        String template,
        String renderedSentence,
        List<ElementEntry> elements
) {

    public ConceptEntry {
        elements = elements != null ? List.copyOf(elements) : List.of();
    }
}
