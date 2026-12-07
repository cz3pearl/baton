package me.mzj.baton.concept.io;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

@JsonTypeInfo(
        use = JsonTypeInfo.Id.NAME,
        include = JsonTypeInfo.As.EXISTING_PROPERTY,
        property = "kind",
        visible = true
)
@JsonSubTypes({
        @JsonSubTypes.Type(value = DescribedElementEntry.class, name = ElementEntry.KIND_DESCRIBED),
        @JsonSubTypes.Type(value = LinkedElementEntry.class, name = ElementEntry.KIND_LINKED)
})
public sealed interface ElementEntry permits DescribedElementEntry, LinkedElementEntry {

    String KIND_DESCRIBED = "DESCRIBED";
    String KIND_LINKED = "LINKED";

    String key();

    String name();

    String kind();
}
