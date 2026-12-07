package me.mzj.baton.concept;

public record ValidationIssue(
        ValidationRule rule,
        ConceptKey concept,
        String subject,
        String message
) {
}
