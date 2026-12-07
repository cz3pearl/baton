package me.mzj.baton.concept;

import java.util.List;
import java.util.Optional;

public record ConceptDefinition(
        ConceptKey key,
        String name,
        String template,
        List<Element> elements
) {

    public ConceptDefinition {
        elements = List.copyOf(elements);
    }

    public String renderSentence() {
        String sentence = template;
        for (Element element : elements) {
            sentence = sentence.replace("{" + element.key().value() + "}", element.name());
        }
        return sentence;
    }

    public Optional<Element> findElement(ElementKey elementKey) {
        return elements.stream()
                .filter(element -> element.key().equals(elementKey))
                .findFirst();
    }
}
