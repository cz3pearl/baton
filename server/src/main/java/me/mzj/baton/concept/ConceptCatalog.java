package me.mzj.baton.concept;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public class ConceptCatalog {

    private final Map<ConceptKey, ConceptDefinition> definitions;

    public ConceptCatalog(Collection<ConceptDefinition> definitions) {
        Map<ConceptKey, ConceptDefinition> map = new LinkedHashMap<>();
        for (ConceptDefinition definition : definitions) {
            map.put(definition.key(), definition);
        }
        this.definitions = Collections.unmodifiableMap(map);
    }

    public static ConceptCatalog of(ConceptDefinition... definitions) {
        return new ConceptCatalog(List.of(definitions));
    }

    public Optional<ConceptDefinition> find(ConceptKey key) {
        return Optional.ofNullable(definitions.get(key));
    }

    public String renderSentence(ConceptKey key) {
        return find(key).orElseThrow().renderSentence();
    }

    public String descriptionOf(Element element) {
        return switch (element) {
            case DescribedElement described -> described.description();
            case LinkedElement linked -> renderSentence(linked.childConcept());
        };
    }

    public String criterionOf(Element element) {
        return switch (element) {
            case DescribedElement described -> described.criterion();
            case LinkedElement linked -> {
                ConceptDefinition child = find(linked.childConcept()).orElseThrow();
                yield "下一层「" + child.name() + "」的各个要素都写清楚";
            }
        };
    }

    public String expandTree(ConceptKey rootKey) {
        ConceptDefinition root = find(rootKey).orElseThrow();
        List<String> lines = new ArrayList<>();
        lines.add(root.name());
        appendElements(root.elements(), 1, lines);
        return String.join("\n", lines);
    }

    private void appendElements(List<Element> elements, int depth, List<String> lines) {
        String indent = "  ".repeat(depth);
        for (Element element : elements) {
            switch (element) {
                case DescribedElement described ->
                        lines.add(indent + described.name() + terminationSuffix(described.termination()));
                case LinkedElement linked -> {
                    lines.add(indent + linked.name());
                    ConceptDefinition child = find(linked.childConcept()).orElseThrow();
                    appendElements(child.elements(), depth + 1, lines);
                }
            }
        }
    }

    private static String terminationSuffix(TerminationStatus status) {
        return switch (status) {
            case LEAF -> "";
            case SPLIT -> "（要拆，尚未建立下一层）";
            case DEFERRED -> "（本阶段不拆）";
            case UNDECIDED -> "（待定）";
        };
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ConceptCatalog that)) {
            return false;
        }
        return definitions.equals(that.definitions);
    }

    @Override
    public int hashCode() {
        return definitions.hashCode();
    }

    @Override
    public String toString() {
        return "ConceptCatalog" + definitions.values();
    }
}
