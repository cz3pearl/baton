package me.mzj.baton.concept;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.stream.Collectors;
import me.mzj.baton.concept.ConceptDefinitionRepository.ConceptVersionRef;
import org.springframework.stereotype.Service;

@Service
public class ConceptQueryService {

    public record ConceptSummaryView(
            String conceptKey,
            String name,
            int latestVersionNo,
            int elementCount,
            int validationIssueCount,
            LocalDateTime createdAt
    ) {
    }

    public record ConceptVersionSummaryView(
            int versionNo,
            LocalDateTime createdAt,
            String changeNote
    ) {
    }

    public record ConceptVersionDetailView(
            String conceptKey,
            String name,
            int versionNo,
            LocalDateTime createdAt,
            String changeNote,
            String template,
            String renderedSentence,
            List<ConceptElementView> elements,
            List<ValidationIssueView> validationIssues,
            List<ConceptVersionRefView> referencedBy
    ) {
    }

    public record ConceptElementView(
            String elementKey,
            String name,
            String kind,
            String description,
            String criterion,
            String termination,
            String childConceptKey,
            String childConceptName,
            Integer childVersionNo
    ) {
    }

    public record ValidationIssueView(
            String rule,
            String ruleDescription,
            String conceptKey,
            String subject,
            String message
    ) {
    }

    public record ConceptVersionRefView(
            String conceptKey,
            String conceptName,
            int versionNo
    ) {
    }

    public record ConceptTreeView(
            String conceptKey,
            String name,
            int versionNo,
            List<ConceptTreeNodeView> children
    ) {
    }

    public record ConceptTreeNodeView(
            String elementKey,
            String name,
            String termination,
            String childConceptKey,
            String childConceptName,
            Integer childVersionNo,
            List<ConceptTreeNodeView> children
    ) {
    }

    private final ConceptDefinitionRepository repository;
    private final ConceptValidator validator = new ConceptValidator();

    public ConceptQueryService(ConceptDefinitionRepository repository) {
        this.repository = repository;
    }

    public List<ConceptSummaryView> listConcepts() {
        List<ConceptVersion> allVersions = repository.listAllVersions();
        if (allVersions.isEmpty()) {
            return List.of();
        }
        ConceptCatalog catalog = ConceptCatalog.ofVersions(allVersions);

        Map<ConceptKey, ConceptVersion> latestByConcept = new LinkedHashMap<>();
        for (ConceptVersion version : allVersions) {
            ConceptVersion existing = latestByConcept.get(version.concept());
            if (existing == null || version.versionNo() > existing.versionNo()) {
                latestByConcept.put(version.concept(), version);
            }
        }

        List<ConceptSummaryView> summaries = new ArrayList<>(latestByConcept.size());
        for (ConceptVersion latest : latestByConcept.values()) {
            ConceptDefinition content = latest.content();
            List<ValidationIssue> issues = validator.validateVersion(
                    catalog, latest.concept(), latest.versionNo()
            );
            summaries.add(new ConceptSummaryView(
                    latest.concept().value(),
                    content.name(),
                    latest.versionNo(),
                    content.elements().size(),
                    issues.size(),
                    latest.createdAt()
            ));
        }
        return List.copyOf(summaries);
    }

    public List<ConceptVersionSummaryView> listVersions(String rawConceptKey) {
        ConceptKey conceptKey = parseConceptKey(rawConceptKey);
        List<ConceptVersion> versions = repository.listVersions(conceptKey);
        if (versions.isEmpty()) {
            if (!repository.existsConcept(conceptKey)) {
                throw new NoSuchElementException("概念不存在: " + conceptKey.value());
            }
            return List.of();
        }
        return versions.stream()
                .sorted(Comparator.comparingInt(ConceptVersion::versionNo).reversed())
                .map(v -> new ConceptVersionSummaryView(
                        v.versionNo(),
                        v.createdAt(),
                        v.changeNote()
                ))
                .toList();
    }

    public ConceptVersionDetailView getVersionDetail(String rawConceptKey, int versionNo) {
        ConceptKey conceptKey = parseConceptKey(rawConceptKey);
        if (versionNo < 1) {
            throw new NoSuchElementException("概念版本不存在: " + conceptKey.value() + " v" + versionNo);
        }
        ConceptVersion targetVersion = repository.findVersion(conceptKey, versionNo)
                .orElseThrow(() -> new NoSuchElementException(
                        "概念版本不存在: " + conceptKey.value() + " v" + versionNo
                ));

        ConceptCatalog catalog = repository.loadCatalog();
        ConceptDefinition content = targetVersion.content();

        List<ConceptElementView> elementViews = new ArrayList<>(content.elements().size());
        for (Element element : content.elements()) {
            elementViews.add(toElementView(element, catalog));
        }

        List<ValidationIssueView> issueViews = validator.validateVersion(catalog, conceptKey, versionNo)
                .stream()
                .map(issue -> new ValidationIssueView(
                        issue.rule().code(),
                        issue.rule().description(),
                        issue.concept().value(),
                        issue.subject(),
                        issue.message()
                ))
                .toList();

        List<ConceptVersionRef> refs = repository.findReferencingVersions(conceptKey, versionNo);
        List<ConceptVersionRefView> refViews = refs.stream()
                .map(ref -> new ConceptVersionRefView(
                        ref.concept().value(),
                        ref.conceptName(),
                        ref.versionNo()
                ))
                .toList();

        return new ConceptVersionDetailView(
                conceptKey.value(),
                content.name(),
                targetVersion.versionNo(),
                targetVersion.createdAt(),
                targetVersion.changeNote(),
                content.template(),
                content.renderSentence(),
                List.copyOf(elementViews),
                issueViews,
                refViews
        );
    }

    public ConceptTreeView getVersionTree(String rawConceptKey, int versionNo) {
        ConceptKey conceptKey = parseConceptKey(rawConceptKey);
        if (versionNo < 1) {
            throw new NoSuchElementException("概念版本不存在: " + conceptKey.value() + " v" + versionNo);
        }
        ConceptCatalog catalog = repository.loadCatalog();
        ConceptDefinition root = catalog.find(conceptKey, versionNo)
                .orElseThrow(() -> new NoSuchElementException(
                        "概念版本不存在: " + conceptKey.value() + " v" + versionNo
                ));

        List<ActivePathNode> activePath = new ArrayList<>();
        activePath.add(new ActivePathNode(versionNo, root));
        List<ConceptTreeNodeView> children = buildTreeChildren(versionNo, root, catalog, activePath);
        return new ConceptTreeView(
                conceptKey.value(),
                root.name(),
                versionNo,
                children
        );
    }

    private static ConceptElementView toElementView(Element element, ConceptCatalog catalog) {
        return switch (element) {
            case DescribedElement described -> new ConceptElementView(
                    described.key().value(),
                    described.name(),
                    "DESCRIBED",
                    described.description(),
                    described.criterion(),
                    described.termination().name(),
                    null,
                    null,
                    null
            );
            case LinkedElement linked -> {
                Optional<ConceptDefinition> childOpt = catalog.find(
                        linked.childConcept(), linked.childVersion()
                );
                String derivedDescription = childOpt
                        .map(ConceptDefinition::renderSentence)
                        .orElse(null);
                String derivedCriterion = childOpt
                        .map(child -> "下一层「" + child.name() + "」的各个要素都写清楚")
                        .orElse(null);
                String childName = childOpt
                        .map(ConceptDefinition::name)
                        .orElseGet(() -> catalog.find(linked.childConcept())
                                .map(ConceptDefinition::name)
                                .orElse(linked.childConcept().value()));
                yield new ConceptElementView(
                        linked.key().value(),
                        linked.name(),
                        "LINKED",
                        derivedDescription,
                        derivedCriterion,
                        null,
                        linked.childConcept().value(),
                        childName,
                        linked.childVersion()
                );
            }
        };
    }

    private static List<ConceptTreeNodeView> buildTreeChildren(
            int parentVersionNo,
            ConceptDefinition parent,
            ConceptCatalog catalog,
            List<ActivePathNode> activePath) {
        List<ConceptTreeNodeView> result = new ArrayList<>(parent.elements().size());
        for (Element element : parent.elements()) {
            switch (element) {
                case DescribedElement described -> result.add(new ConceptTreeNodeView(
                        described.key().value(),
                        described.name(),
                        described.termination().name(),
                        null,
                        null,
                        null,
                        List.of()
                ));
                case LinkedElement linked -> {
                    ConceptDefinition child = catalog.find(linked.childConcept(), linked.childVersion())
                            .orElseThrow(() -> new IllegalStateException(
                                    "概念「" + parent.name() + "」(" + parent.key().value()
                                            + " v" + parentVersionNo + ") 的要素「" + linked.name()
                                            + "」指向不存在的下一层概念版本: "
                                            + linked.childConcept().value() + " v" + linked.childVersion()
                            ));
                    ActivePathNode childNode = new ActivePathNode(linked.childVersion(), child);
                    int cycleIdx = indexOfConcept(activePath, child.key());
                    if (cycleIdx >= 0) {
                        throw new IllegalStateException(
                                "下一层概念链接成环: " + formatCyclePath(activePath, cycleIdx, childNode)
                        );
                    }
                    activePath.add(childNode);
                    List<ConceptTreeNodeView> subChildren;
                    try {
                        subChildren = buildTreeChildren(linked.childVersion(), child, catalog, activePath);
                    } finally {
                        activePath.removeLast();
                    }
                    result.add(new ConceptTreeNodeView(
                            linked.key().value(),
                            linked.name(),
                            null,
                            linked.childConcept().value(),
                            child.name(),
                            linked.childVersion(),
                            subChildren
                    ));
                }
            }
        }
        return List.copyOf(result);
    }

    private static int indexOfConcept(List<ActivePathNode> activePath, ConceptKey key) {
        for (int i = 0; i < activePath.size(); i++) {
            if (activePath.get(i).definition().key().equals(key)) {
                return i;
            }
        }
        return -1;
    }

    private static String formatCyclePath(
            List<ActivePathNode> activePath,
            int cycleStartIndex,
            ActivePathNode closingNode) {
        List<ActivePathNode> nodes = new ArrayList<>(activePath.subList(cycleStartIndex, activePath.size()));
        nodes.add(closingNode);
        String names = nodes.stream()
                .map(n -> n.definition().name())
                .collect(Collectors.joining(" -> "));
        String keys = nodes.stream()
                .map(n -> n.definition().key().value())
                .collect(Collectors.joining(" -> "));
        String versioned = nodes.stream()
                .map(n -> n.definition().key().value() + " v" + n.versionNo())
                .collect(Collectors.joining(" -> "));
        return names + " (" + keys + ", 版本路径: " + versioned + ")";
    }

    private static ConceptKey parseConceptKey(String rawConceptKey) {
        if (rawConceptKey == null || rawConceptKey.isBlank()) {
            throw new NoSuchElementException("概念标识不能为空");
        }
        return new ConceptKey(rawConceptKey.trim());
    }

    private record ActivePathNode(int versionNo, ConceptDefinition definition) {
    }
}
