package me.mzj.baton.concept;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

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

    public Collection<ConceptDefinition> definitions() {
        return definitions.values();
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
        ConceptDefinition root = find(rootKey)
                .orElseThrow(() -> new IllegalStateException("概念不存在: " + rootKey.value()));
        List<String> lines = new ArrayList<>();
        List<ConceptDefinition> activePath = new ArrayList<>();
        activePath.add(root);
        lines.add(root.name());
        appendElements(root, 1, lines, activePath);
        return String.join("\n", lines);
    }

    private void appendElements(
            ConceptDefinition parent,
            int depth,
            List<String> lines,
            List<ConceptDefinition> activePath) {
        String indent = "  ".repeat(depth);
        for (Element element : parent.elements()) {
            switch (element) {
                case DescribedElement described ->
                        lines.add(indent + described.name() + terminationSuffix(described.termination()));
                case LinkedElement linked -> {
                    ConceptDefinition child = find(linked.childConcept())
                            .orElseThrow(() -> new IllegalStateException(
                                    "概念「" + parent.name() + "」(" + parent.key().value()
                                            + ") 的要素「" + linked.name() + "」指向不存在的下一层概念: "
                                            + linked.childConcept().value()
                            ));
                    int cycleStartIndex = indexOfConcept(activePath, child.key());
                    if (cycleStartIndex >= 0) {
                        throw new IllegalStateException(
                                "下一层概念链接成环: " + formatCyclePath(activePath, cycleStartIndex, child)
                        );
                    }
                    lines.add(indent + linked.name());
                    activePath.add(child);
                    try {
                        appendElements(child, depth + 1, lines, activePath);
                    } finally {
                        activePath.removeLast();
                    }
                }
            }
        }
    }

    private static int indexOfConcept(List<ConceptDefinition> path, ConceptKey key) {
        for (int i = 0; i < path.size(); i++) {
            if (path.get(i).key().equals(key)) {
                return i;
            }
        }
        return -1;
    }

    private static String formatCyclePath(
            List<ConceptDefinition> activePath,
            int cycleStartIndex,
            ConceptDefinition closingConcept) {
        List<ConceptDefinition> cycleNodes = new ArrayList<>(
                activePath.subList(cycleStartIndex, activePath.size())
        );
        cycleNodes.add(closingConcept);
        String namesPath = cycleNodes.stream()
                .map(ConceptDefinition::name)
                .collect(Collectors.joining(" -> "));
        String keysPath = cycleNodes.stream()
                .map(def -> def.key().value())
                .collect(Collectors.joining(" -> "));
        return namesPath + " (" + keysPath + ")";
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
