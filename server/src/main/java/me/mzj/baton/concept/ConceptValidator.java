package me.mzj.baton.concept;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class ConceptValidator {

    private static final Pattern SLOT_PATTERN = Pattern.compile("\\{([a-z][a-z0-9_]*)\\}");

    public List<ValidationIssue> validate(ConceptCatalog catalog) {
        List<ValidationIssue> issues = new ArrayList<>();
        for (ConceptDefinition definition : catalog.definitions()) {
            validateSingleDefinition(definition, catalog, issues);
        }
        validateNoCycles(catalog, issues);
        return List.copyOf(issues);
    }

    private static void validateSingleDefinition(
            ConceptDefinition definition,
            ConceptCatalog catalog,
            List<ValidationIssue> issues) {
        List<Element> elements = definition.elements();
        if (elements.isEmpty()) {
            issues.add(new ValidationIssue(
                    ValidationRule.V1,
                    definition.key(),
                    definition.key().value(),
                    "概念「" + definition.name() + "」至少需要包含一个要素"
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
                        "概念「" + definition.name() + "」的定义句包含未定义要素的多余槽位: {" + slotKey + "}"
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
                        "概念「" + definition.name() + "」的要素「" + element.name() + "」(" + elemKey + ") 未出现在定义句槽位中"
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
                        "概念「" + definition.name() + "」的定义句槽位 {" + entry.getKey() + "} 重复出现了 "
                                + entry.getValue() + " 次"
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
                        "概念「" + definition.name() + "」内存在重复的要素标识: " + element.key().value()
                ));
            }
            if (!seenNames.add(element.name()) && reportedDupNames.add(element.name())) {
                issues.add(new ValidationIssue(
                        ValidationRule.V5,
                        definition.key(),
                        element.key().value(),
                        "概念「" + definition.name() + "」内存在重复的要素名称: " + element.name()
                ));
            }
        }

        // V6 (存在性): 下一层必须指向目录里存在的概念
        for (Element element : elements) {
            if (element instanceof LinkedElement linked && catalog.find(linked.childConcept()).isEmpty()) {
                issues.add(new ValidationIssue(
                        ValidationRule.V6,
                        definition.key(),
                        linked.childConcept().value(),
                        "概念「" + definition.name() + "」的要素「" + linked.name() + "」指向不存在的下一层概念: "
                                + linked.childConcept().value()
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

    private static void validateNoCycles(ConceptCatalog catalog, List<ValidationIssue> issues) {
        List<ConceptDefinition> nodes = List.copyOf(catalog.definitions());
        int n = nodes.size();
        if (n == 0) {
            return;
        }

        Map<ConceptKey, Integer> indexByKey = new HashMap<>(n * 2);
        for (int i = 0; i < n; i++) {
            indexByKey.put(nodes.get(i).key(), i);
        }

        List<List<Integer>> outgoing = new ArrayList<>(n);
        List<List<Integer>> incoming = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            outgoing.add(new ArrayList<>());
            incoming.add(new ArrayList<>());
        }

        for (int u = 0; u < n; u++) {
            Set<Integer> distinctTargets = new LinkedHashSet<>();
            for (Element element : nodes.get(u).elements()) {
                if (element instanceof LinkedElement linked) {
                    Integer v = indexByKey.get(linked.childConcept());
                    if (v != null && distinctTargets.add(v)) {
                        outgoing.get(u).add(v);
                        incoming.get(v).add(u);
                    }
                }
            }
        }

        Set<List<Integer>> reportedCycles = new HashSet<>();
        for (int start = 0; start < n; start++) {
            Set<Integer> canReachStart = computeNodesReachingStart(start, incoming);
            if (!canReachStart.contains(start)) {
                continue;
            }
            List<Integer> currentPath = new ArrayList<>();
            Set<Integer> onPath = new HashSet<>();
            currentPath.add(start);
            onPath.add(start);
            findElementaryCyclesFromStart(
                    start,
                    start,
                    outgoing,
                    canReachStart,
                    currentPath,
                    onPath,
                    reportedCycles,
                    nodes,
                    issues
            );
        }
    }

    private static Set<Integer> computeNodesReachingStart(int start, List<List<Integer>> incoming) {
        Set<Integer> reachable = new HashSet<>();
        Deque<Integer> queue = new ArrayDeque<>();
        for (int pred : incoming.get(start)) {
            if (pred >= start && reachable.add(pred)) {
                queue.push(pred);
            }
        }
        while (!queue.isEmpty()) {
            int curr = queue.pop();
            for (int pred : incoming.get(curr)) {
                if (pred >= start && reachable.add(pred)) {
                    queue.push(pred);
                }
            }
        }
        return reachable;
    }

    private static void findElementaryCyclesFromStart(
            int start,
            int current,
            List<List<Integer>> outgoing,
            Set<Integer> canReachStart,
            List<Integer> currentPath,
            Set<Integer> onPath,
            Set<List<Integer>> reportedCycles,
            List<ConceptDefinition> nodes,
            List<ValidationIssue> issues) {
        for (int next : outgoing.get(current)) {
            if (next < start || !canReachStart.contains(next)) {
                continue;
            }
            if (next == start) {
                List<Integer> cycleSignature = List.copyOf(currentPath);
                if (reportedCycles.add(cycleSignature)) {
                    ConceptDefinition startDef = nodes.get(start);
                    issues.add(new ValidationIssue(
                            ValidationRule.V6,
                            startDef.key(),
                            startDef.key().value(),
                            "下一层概念链接成环: " + formatCycleMessage(currentPath, start, nodes)
                    ));
                }
            } else if (onPath.add(next)) {
                currentPath.add(next);
                findElementaryCyclesFromStart(
                        start,
                        next,
                        outgoing,
                        canReachStart,
                        currentPath,
                        onPath,
                        reportedCycles,
                        nodes,
                        issues
                );
                currentPath.removeLast();
                onPath.remove(next);
            }
        }
    }

    private static String formatCycleMessage(
            List<Integer> cycleIndices,
            int closingIndex,
            List<ConceptDefinition> nodes) {
        List<ConceptDefinition> cycleDefs = new ArrayList<>(cycleIndices.size() + 1);
        for (int idx : cycleIndices) {
            cycleDefs.add(nodes.get(idx));
        }
        cycleDefs.add(nodes.get(closingIndex));
        String names = cycleDefs.stream()
                .map(ConceptDefinition::name)
                .collect(Collectors.joining(" -> "));
        String keys = cycleDefs.stream()
                .map(def -> def.key().value())
                .collect(Collectors.joining(" -> "));
        return names + " (" + keys + ")";
    }
}
