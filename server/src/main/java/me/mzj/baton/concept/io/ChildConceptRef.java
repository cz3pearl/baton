package me.mzj.baton.concept.io;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChildConceptRef(
        String concept,
        Integer version
) {
}
