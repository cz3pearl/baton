package me.mzj.baton.concept;

public record DescribedElement(
        ElementKey key,
        String name,
        String description,
        String criterion,
        TerminationStatus termination
) implements Element, SubmittedElement {
}
