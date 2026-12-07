package me.mzj.baton.concept;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

public class ConceptCatalog {

    private final Map<ConceptKey, NavigableMap<Integer, ConceptDefinition>> versionsByConcept;

    public ConceptCatalog(Map<ConceptKey, ? extends Map<Integer, ConceptDefinition>> definitionsByVersion) {
        Objects.requireNonNull(definitionsByVersion, "definitionsByVersion must not be null");
        Map<ConceptKey, NavigableMap<Integer, ConceptDefinition>> outer = new LinkedHashMap<>();
        for (Map.Entry<ConceptKey, ? extends Map<Integer, ConceptDefinition>> entry : definitionsByVersion.entrySet()) {
            ConceptKey conceptKey = Objects.requireNonNull(entry.getKey(), "conceptKey must not be null");
            Map<Integer, ConceptDefinition> rawVersions = Objects.requireNonNull(
                    entry.getValue(), "version map must not be null"
            );
            if (rawVersions.isEmpty()) {
                continue;
            }
            NavigableMap<Integer, ConceptDefinition> sorted = new TreeMap<>();
            for (Map.Entry<Integer, ConceptDefinition> verEntry : rawVersions.entrySet()) {
                int versionNo = Objects.requireNonNull(verEntry.getKey(), "versionNo must not be null");
                if (versionNo < 1) {
                    throw new IllegalArgumentException("versionNo must be >= 1, got: " + versionNo);
                }
                ConceptDefinition def = Objects.requireNonNull(verEntry.getValue(), "definition must not be null");
                if (!conceptKey.equals(def.key())) {
                    throw new IllegalArgumentException(
                            "Concept key mismatch: map key " + conceptKey.value()
                                    + " vs definition key " + def.key().value()
                    );
                }
                sorted.put(versionNo, def);
            }
            outer.put(conceptKey, Collections.unmodifiableNavigableMap(sorted));
        }
        this.versionsByConcept = Collections.unmodifiableMap(outer);
    }

    public static ConceptCatalog ofVersions(Collection<ConceptVersion> versions) {
        Objects.requireNonNull(versions, "versions must not be null");
        Map<ConceptKey, Map<Integer, ConceptDefinition>> grouped = new LinkedHashMap<>();
        for (ConceptVersion version : versions) {
            Objects.requireNonNull(version, "version must not be null");
            Map<Integer, ConceptDefinition> perConcept = grouped.computeIfAbsent(
                    version.concept(), k -> new LinkedHashMap<>()
            );
            ConceptDefinition previous = perConcept.put(version.versionNo(), version.content());
            if (previous != null) {
                throw new IllegalArgumentException(
                        "Duplicate concept version in catalog: "
                                + version.concept().value() + " v" + version.versionNo()
                );
            }
        }
        return new ConceptCatalog(grouped);
    }

    public static ConceptCatalog ofVersions(ConceptVersion... versions) {
        return ofVersions(Arrays.asList(versions));
    }

    public static ConceptCatalog of(ConceptDefinition... v1Definitions) {
        List<ConceptVersion> versions = new ArrayList<>(v1Definitions.length);
        for (ConceptDefinition definition : v1Definitions) {
            versions.add(ConceptVersion.of(1, definition));
        }
        return ofVersions(versions);
    }

    public Set<ConceptKey> conceptKeys() {
        return versionsByConcept.keySet();
    }

    public NavigableMap<Integer, ConceptDefinition> versionsOf(ConceptKey key) {
        NavigableMap<Integer, ConceptDefinition> versions = versionsByConcept.get(key);
        return versions != null ? versions : Collections.emptyNavigableMap();
    }

    public OptionalInt latestVersionNo(ConceptKey key) {
        NavigableMap<Integer, ConceptDefinition> versions = versionsByConcept.get(key);
        if (versions == null || versions.isEmpty()) {
            return OptionalInt.empty();
        }
        return OptionalInt.of(versions.lastKey());
    }

    public Optional<ConceptDefinition> findLatest(ConceptKey key) {
        NavigableMap<Integer, ConceptDefinition> versions = versionsByConcept.get(key);
        if (versions == null || versions.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(versions.lastEntry().getValue());
    }

    public Optional<ConceptDefinition> find(ConceptKey key) {
        return findLatest(key);
    }

    public Optional<ConceptDefinition> find(ConceptKey key, int versionNo) {
        NavigableMap<Integer, ConceptDefinition> versions = versionsByConcept.get(key);
        if (versions == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(versions.get(versionNo));
    }

    public String renderSentence(ConceptKey key) {
        return findLatest(key)
                .orElseThrow(() -> new IllegalStateException("概念不存在: " + key.value()))
                .renderSentence();
    }

    public String renderSentence(ConceptKey key, int versionNo) {
        return find(key, versionNo)
                .orElseThrow(() -> new IllegalStateException(
                        "概念版本不存在: " + key.value() + " v" + versionNo
                ))
                .renderSentence();
    }

    public String descriptionOf(Element element) {
        return switch (element) {
            case DescribedElement described -> described.description();
            case LinkedElement linked -> renderSentence(linked.childConcept(), linked.childVersion());
        };
    }

    public String criterionOf(Element element) {
        return switch (element) {
            case DescribedElement described -> described.criterion();
            case LinkedElement linked -> {
                ConceptDefinition child = find(linked.childConcept(), linked.childVersion())
                        .orElseThrow(() -> new IllegalStateException(
                                "概念版本不存在: " + linked.childConcept().value() + " v" + linked.childVersion()
                        ));
                yield "下一层「" + child.name() + "」的各个要素都写清楚";
            }
        };
    }

    public String expandTree(ConceptKey rootKey) {
        int latestVersion = latestVersionNo(rootKey)
                .orElseThrow(() -> new IllegalStateException("概念不存在: " + rootKey.value()));
        return expandTree(rootKey, latestVersion);
    }

    public String expandTree(ConceptKey rootKey, int versionNo) {
        ConceptDefinition root = find(rootKey, versionNo)
                .orElseThrow(() -> new IllegalStateException(
                        "概念版本不存在: " + rootKey.value() + " v" + versionNo
                ));
        List<String> lines = new ArrayList<>();
        List<PathEntry> activePath = new ArrayList<>();
        activePath.add(new PathEntry(versionNo, root));
        lines.add(root.name());
        appendElements(versionNo, root, 1, lines, activePath);
        return String.join("\n", lines);
    }

    private void appendElements(
            int parentVersionNo,
            ConceptDefinition parent,
            int depth,
            List<String> lines,
            List<PathEntry> activePath) {
        String indent = "  ".repeat(depth);
        for (Element element : parent.elements()) {
            switch (element) {
                case DescribedElement described ->
                        lines.add(indent + described.name() + terminationSuffix(described.termination()));
                case LinkedElement linked -> {
                    ConceptDefinition child = find(linked.childConcept(), linked.childVersion())
                            .orElseThrow(() -> new IllegalStateException(
                                    "概念「" + parent.name() + "」(" + parent.key().value()
                                            + " v" + parentVersionNo + ") 的要素「" + linked.name()
                                            + "」指向不存在的下一层概念版本: "
                                            + linked.childConcept().value() + " v" + linked.childVersion()
                            ));
                    PathEntry childEntry = new PathEntry(linked.childVersion(), child);
                    int cycleStartIndex = indexOfConcept(activePath, child.key());
                    if (cycleStartIndex >= 0) {
                        throw new IllegalStateException(
                                "下一层概念链接成环: " + formatCyclePath(activePath, cycleStartIndex, childEntry)
                        );
                    }
                    lines.add(indent + linked.name());
                    activePath.add(childEntry);
                    try {
                        appendElements(linked.childVersion(), child, depth + 1, lines, activePath);
                    } finally {
                        activePath.removeLast();
                    }
                }
            }
        }
    }

    private static int indexOfConcept(List<PathEntry> path, ConceptKey key) {
        for (int i = 0; i < path.size(); i++) {
            if (path.get(i).definition().key().equals(key)) {
                return i;
            }
        }
        return -1;
    }

    private static String formatCyclePath(
            List<PathEntry> activePath,
            int cycleStartIndex,
            PathEntry closingEntry) {
        List<PathEntry> cycleNodes = new ArrayList<>(
                activePath.subList(cycleStartIndex, activePath.size())
        );
        cycleNodes.add(closingEntry);
        String namesPath = cycleNodes.stream()
                .map(entry -> entry.definition().name())
                .collect(Collectors.joining(" -> "));
        String keysPath = cycleNodes.stream()
                .map(entry -> entry.definition().key().value())
                .collect(Collectors.joining(" -> "));
        String versionedPath = cycleNodes.stream()
                .map(entry -> entry.definition().key().value() + " v" + entry.versionNo())
                .collect(Collectors.joining(" -> "));
        return namesPath + " (" + keysPath + ", 版本路径: " + versionedPath + ")";
    }

    private static String terminationSuffix(TerminationStatus status) {
        return switch (status) {
            case LEAF -> "";
            case SPLIT -> "（要拆，尚未建立下一层）";
            case DEFERRED -> "（本阶段不拆）";
            case UNDECIDED -> "（待定）";
        };
    }

    private record PathEntry(int versionNo, ConceptDefinition definition) {
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ConceptCatalog that)) {
            return false;
        }
        return versionsByConcept.equals(that.versionsByConcept);
    }

    @Override
    public int hashCode() {
        return versionsByConcept.hashCode();
    }

    @Override
    public String toString() {
        return "ConceptCatalog" + versionsByConcept;
    }
}
