package me.mzj.baton.concept.io;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.util.List;

@JsonPropertyOrder({"format", "exportedAt", "instructions", "concepts"})
public record ConceptPackage(
        String format,
        String exportedAt,
        String instructions,
        List<ConceptEntry> concepts
) {

    public static final String FORMAT_V1 = "baton-concepts/1";

    public ConceptPackage {
        concepts = concepts != null ? List.copyOf(concepts) : List.of();
    }
}
