package me.mzj.baton.concept;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class ConceptValidator {

    private static final Pattern SLOT_PATTERN = Pattern.compile("\\{([a-z][a-z0-9_]*)\\}");

    public List<ValidationIssue> validate(ConceptCatalog catalog) {
        List<ValidationIssue> issues = new ArrayList<>();
        for (ConceptKey conceptKey : catalog.conceptKeys()) {
            for (Map.Entry<Integer, ConceptDefinition> entry : catalog.versionsOf(conceptKey).entrySet()) {
                validateSingleVersion(entry.getKey(), entry.getValue(), catalog, issues);
            }
        }
        validateNoPathConceptCycles(catalog, null, issues);
        return List.copyOf(issues);
    }

    public List<ValidationIssue> validateVersion(ConceptCatalog catalog, ConceptKey conceptKey, int versionNo) {
        ConceptDefinition definition = catalog.find(conceptKey, versionNo)
                .orElseThrow(() -> new NoSuchElementException(
                        "概念版本不存在: " + conceptKey.value() + " v" + versionNo
                ));
        List<ValidationIssue> issues = new ArrayList<>();
        validateSingleVersion(versionNo, definition, catalog, issues);
        validateNoPathConceptCycles(catalog, new VersionRef(conceptKey, versionNo), issues);
        return List.copyOf(issues);
    }

    private static void validateSingleVersion(
            int versionNo,
            ConceptDefinition definition,
            ConceptCatalog catalog,
            List<ValidationIssue> issues) {
        List<Element> elements = definition.elements();
        if (elements.isEmpty()) {
            issues.add(new ValidationIssue(
                    ValidationRule.V1,
                    definition.key(),
                    definition.key().value(),
                    "概念「" + definition.name() + "」(v" + versionNo + ") 至少需要包含一个要素"
            ));
        }

        Map<String, Integer> slotCounts = extractSlotCounts(definition.template());
        Set<String> elementKeyValues = new LinkedHashSet<>();
        for (Element element : elements) {
            elementKeyValues.add(element.key().value());
        }

        // V2: 定义句里的每个槽位都对应本概念的一个要素（不能有多余的槽位）
        for (String slotKey : slotCounts.keySet()) {
            if (!elementKeyValues.contains(slotKey)) {
                issues.add(new ValidationIssue(
                        ValidationRule.V2,
                        definition.key(),
                        slotKey,
                        "概念「" + definition.name() + "」(v" + versionNo + ") 的定义句包含未定义要素的多余槽位: {" + slotKey + "}"
                ));
            }
        }

        // V3: 本概念的每个要素都在定义句里有槽位（不能漏掉要素）
        Set<String> reportedMissingElementSlots = new HashSet<>();
        for (Element element : elements) {
            String elemKey = element.key().value();
            if (!slotCounts.containsKey(elemKey) && reportedMissingElementSlots.add(elemKey)) {
                issues.add(new ValidationIssue(
                        ValidationRule.V3,
                        definition.key(),
                        elemKey,
                        "概念「" + definition.name() + "」(v" + versionNo + ") 的要素「" + element.name()
                                + "」(" + elemKey + ") 未出现在定义句槽位中"
                ));
            }
        }

        // V4: 每个槽位在定义句里只出现一次（不能重复）
        for (Map.Entry<String, Integer> entry : slotCounts.entrySet()) {
            if (entry.getValue() > 1) {
                issues.add(new ValidationIssue(
                        ValidationRule.V4,
                        definition.key(),
                        entry.getKey(),
                        "概念「" + definition.name() + "」(v" + versionNo + ") 的定义句槽位 {" + entry.getKey()
                                + "} 重复出现了 " + entry.getValue() + " 次"
                ));
            }
        }

        // V5: 同一概念内，要素标识不重复，要素名称也不重复
        Set<ElementKey> seenKeys = new HashSet<>();
        Set<ElementKey> reportedDupKeys = new HashSet<>();
        Set<String> seenNames = new HashSet<>();
        Set<String> reportedDupNames = new HashSet<>();
        for (Element element : elements) {
            if (!seenKeys.add(element.key()) && reportedDupKeys.add(element.key())) {
                issues.add(new ValidationIssue(
                        ValidationRule.V5,
                        definition.key(),
                        element.key().value(),
                        "概念「" + definition.name() + "」(v" + versionNo + ") 内存在重复的要素标识: "
                                + element.key().value()
                ));
            }
            if (!seenNames.add(element.name()) && reportedDupNames.add(element.name())) {
                issues.add(new ValidationIssue(
                        ValidationRule.V5,
                        definition.key(),
                        element.key().value(),
                        "概念「" + definition.name() + "」(v" + versionNo + ") 内存在重复的要素名称: " + element.name()
                ));
            }
        }

        // V6 (存在性): 下一层指向的概念版本必须存在
        for (Element element : elements) {
            if (element instanceof LinkedElement linked
                    && catalog.find(linked.childConcept(), linked.childVersion()).isEmpty()) {
                issues.add(new ValidationIssue(
                        ValidationRule.V6,
                        definition.key(),
                        linked.childConcept().value(),
                        "概念「" + definition.name() + "」(v" + versionNo + ") 的要素「" + linked.name()
                                + "」指向不存在的下一层概念版本: "
                                + linked.childConcept().value() + " v" + linked.childVersion()
                ));
            }
        }
    }

    private static Map<String, Integer> extractSlotCounts(String template) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        if (template == null || template.isEmpty()) {
            return counts;
        }
        Matcher matcher = SLOT_PATTERN.matcher(template);
        while (matcher.find()) {
            String slotKey = matcher.group(1);
            counts.merge(slotKey, 1, Integer::sum);
        }
        return counts;
    }

    private static void validateNoPathConceptCycles(
            ConceptCatalog catalog,
            VersionRef onlyStartFrom,
            List<ValidationIssue> issues) {
        List<VersionNode> nodes = new ArrayList<>();
        for (ConceptKey conceptKey : catalog.conceptKeys()) {
            for (Map.Entry<Integer, ConceptDefinition> entry : catalog.versionsOf(conceptKey).entrySet()) {
                nodes.add(new VersionNode(nodes.size(), conceptKey, entry.getKey(), entry.getValue()));
            }
        }
        int n = nodes.size();
        if (n == 0) {
            return;
        }

        Map<VersionRef, VersionNode> nodeByRef = new HashMap<>(n * 2);
        for (VersionNode node : nodes) {
            nodeByRef.put(node.ref(), node);
        }

        List<List<VersionNode>> outgoing = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            outgoing.add(new ArrayList<>());
        }

        for (VersionNode node : nodes) {
            Set<VersionRef> distinctTargets = new LinkedHashSet<>();
            for (Element element : node.definition().elements()) {
                if (element instanceof LinkedElement linked) {
                    VersionRef targetRef = new VersionRef(linked.childConcept(), linked.childVersion());
                    VersionNode targetNode = nodeByRef.get(targetRef);
                    if (targetNode != null && distinctTargets.add(targetRef)) {
                        outgoing.get(node.index()).add(targetNode);
                    }
                }
            }
        }

        Set<List<VersionRef>> reportedLoops = new HashSet<>();
        if (onlyStartFrom != null) {
            VersionNode startNode = nodeByRef.get(onlyStartFrom);
            if (startNode != null) {
                List<VersionNode> path = new ArrayList<>();
                path.add(startNode);
                explorePathsForRepeatedConcepts(outgoing, path, false, reportedLoops, issues);
            }
            return;
        }

        for (VersionNode startNode : nodes) {
            List<VersionNode> path = new ArrayList<>();
            path.add(startNode);
            explorePathsForRepeatedConcepts(outgoing, path, true, reportedLoops, issues);
        }
    }

    private static void explorePathsForRepeatedConcepts(
            List<List<VersionNode>> outgoing,
            List<VersionNode> path,
            boolean rotateClosedCyclesToGlobalMin,
            Set<List<VersionRef>> reportedLoops,
            List<ValidationIssue> issues) {
        VersionNode current = path.getLast();
        for (VersionNode next : outgoing.get(current.index())) {
            int repeatIdx = indexOfConceptInPath(path, next.concept());
            if (repeatIdx >= 0) {
                VersionNode firstNode = path.get(repeatIdx);
                List<VersionNode> body = path.subList(repeatIdx, path.size());

                List<VersionNode> canonicalBody;
                VersionNode closingNode;
                if (rotateClosedCyclesToGlobalMin && firstNode.versionNo() == next.versionNo()) {
                    canonicalBody = rotateToMinIndex(body);
                    closingNode = canonicalBody.getFirst();
                } else {
                    canonicalBody = List.copyOf(body);
                    closingNode = next;
                }

                List<VersionRef> signature = new ArrayList<>(canonicalBody.size() + 1);
                for (VersionNode node : canonicalBody) {
                    signature.add(node.ref());
                }
                signature.add(closingNode.ref());

                if (reportedLoops.add(List.copyOf(signature))) {
                    VersionNode issueOwner = rotateClosedCyclesToGlobalMin
                            ? canonicalBody.getFirst()
                            : path.getFirst();
                    issues.add(new ValidationIssue(
                            ValidationRule.V6,
                            issueOwner.concept(),
                            canonicalBody.getFirst().concept().value(),
                            "下一层概念链接成环: " + formatLoopMessage(canonicalBody, closingNode)
                    ));
                }
            } else {
                path.add(next);
                explorePathsForRepeatedConcepts(
                        outgoing, path, rotateClosedCyclesToGlobalMin, reportedLoops, issues
                );
                path.removeLast();
            }
        }
    }

    private static int indexOfConceptInPath(List<VersionNode> path, ConceptKey conceptKey) {
        for (int i = 0; i < path.size(); i++) {
            if (path.get(i).concept().equals(conceptKey)) {
                return i;
            }
        }
        return -1;
    }

    private static List<VersionNode> rotateToMinIndex(List<VersionNode> cycleBody) {
        int m = cycleBody.size();
        int minPos = 0;
        int minIndex = cycleBody.getFirst().index();
        for (int i = 1; i < m; i++) {
            if (cycleBody.get(i).index() < minIndex) {
                minIndex = cycleBody.get(i).index();
                minPos = i;
            }
        }
        if (minPos == 0) {
            return List.copyOf(cycleBody);
        }
        List<VersionNode> rotated = new ArrayList<>(m);
        for (int i = 0; i < m; i++) {
            rotated.add(cycleBody.get((minPos + i) % m));
        }
        return rotated;
    }

    private static String formatLoopMessage(List<VersionNode> loopBody, VersionNode closingNode) {
        List<VersionNode> fullPath = new ArrayList<>(loopBody.size() + 1);
        fullPath.addAll(loopBody);
        fullPath.add(closingNode);
        String names = fullPath.stream()
                .map(node -> node.definition().name())
                .collect(Collectors.joining(" -> "));
        String keys = fullPath.stream()
                .map(node -> node.concept().value())
                .collect(Collectors.joining(" -> "));
        String versionedKeys = fullPath.stream()
                .map(node -> node.concept().value() + " v" + node.versionNo())
                .collect(Collectors.joining(" -> "));
        return names + " (" + keys + ", 版本路径: " + versionedKeys + ")";
    }

    private record VersionRef(ConceptKey concept, int versionNo) {
    }

    private record VersionNode(int index, ConceptKey concept, int versionNo, ConceptDefinition definition) {
        VersionRef ref() {
            return new VersionRef(concept, versionNo);
        }
    }
}
