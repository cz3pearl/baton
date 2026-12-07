package me.mzj.baton.concept.io;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import me.mzj.baton.concept.DescribedElement;
import me.mzj.baton.concept.TerminationStatus;

@JsonPropertyOrder({"key", "name", "kind", "description", "criterion", "termination"})
public record DescribedElementEntry(
        String key,
        String name,
        String kind,
        String description,
        String criterion,
        TerminationStatus termination
) implements ElementEntry {

    public DescribedElementEntry {
        if (kind == null || kind.isBlank()) {
            kind = KIND_DESCRIBED;
        }
    }

    public static DescribedElementEntry from(DescribedElement element) {
        return new DescribedElementEntry(
                element.key().value(),
                element.name(),
                KIND_DESCRIBED,
                element.description(),
                element.criterion(),
                element.termination()
        );
    }
}
