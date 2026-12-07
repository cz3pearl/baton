package me.mzj.baton.concept;

import java.time.LocalDateTime;
import java.util.Objects;

public record ConceptVersion(
        ConceptKey concept,
        int versionNo,
        String changeNote,
        LocalDateTime createdAt,
        ConceptDefinition content
) {

    public ConceptVersion {
        Objects.requireNonNull(concept, "concept must not be null");
        Objects.requireNonNull(content, "content must not be null");
        if (!concept.equals(content.key())) {
            throw new IllegalArgumentException(
                    "ConceptVersion concept " + concept.value()
                            + " does not match content key " + content.key().value()
            );
        }
        if (versionNo < 1) {
            throw new IllegalArgumentException("versionNo must be >= 1, got: " + versionNo);
        }
    }

    public static ConceptVersion of(int versionNo, ConceptDefinition content) {
        return new ConceptVersion(content.key(), versionNo, null, null, content);
    }

    public static ConceptVersion of(int versionNo, String changeNote, ConceptDefinition content) {
        return new ConceptVersion(content.key(), versionNo, changeNote, null, content);
    }
}
