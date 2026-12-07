package me.mzj.baton.concept;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.Set;
import me.mzj.baton.concept.ConceptDefinitionRepository.ConceptRecord;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ConceptVersionService {

    public enum VersionAction {
        CREATED,
        UPDATED,
        UNCHANGED;

        public String describe(int versionNo) {
            return switch (this) {
                case CREATED -> "新建 v" + versionNo;
                case UPDATED -> "生成 v" + versionNo;
                case UNCHANGED -> "无变化";
            };
        }
    }

    public enum IssueType {
        CONFLICT("冲突"),
        NAME("名称"),
        MISSING_CHANGE_NOTE("缺少变更说明"),
        LINK("链接"),
        VALIDATION("校验");

        private final String label;

        IssueType(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public record FieldChange(
            String field,
            String oldValue,
            String newValue
    ) {

        public FieldChange {
            Objects.requireNonNull(field, "field must not be null");
        }
    }

    public record ElementDiff(
            List<ElementKey> added,
            List<ElementKey> removed,
            Map<ElementKey, List<FieldChange>> modified
    ) {

        public ElementDiff {
            added = List.copyOf(Objects.requireNonNull(added, "added must not be null"));
            removed = List.copyOf(Objects.requireNonNull(removed, "removed must not be null"));
            Objects.requireNonNull(modified, "modified must not be null");
            Map<ElementKey, List<FieldChange>> copied = new LinkedHashMap<>();
            for (Map.Entry<ElementKey, List<FieldChange>> entry : modified.entrySet()) {
                copied.put(
                        Objects.requireNonNull(entry.getKey(), "elementKey must not be null"),
                        List.copyOf(Objects.requireNonNull(entry.getValue(), "fieldChanges must not be null"))
                );
            }
            modified = Collections.unmodifiableMap(copied);
        }

        public static ElementDiff empty() {
            return new ElementDiff(List.of(), List.of(), Map.of());
        }
    }

    public record ConceptSubmitOutcome(
            ConceptKey concept,
            VersionAction action,
            int versionNo,
            String summary,
            ElementDiff elementDiff
    ) {

        public ConceptSubmitOutcome {
            Objects.requireNonNull(concept, "concept must not be null");
            Objects.requireNonNull(action, "action must not be null");
            Objects.requireNonNull(summary, "summary must not be null");
            Objects.requireNonNull(elementDiff, "elementDiff must not be null");
        }
    }

    public record SubmitIssue(
            IssueType type,
            ConceptKey concept,
            ElementKey element,
            ValidationRule rule,
            String message
    ) {

        public SubmitIssue {
            Objects.requireNonNull(type, "type must not be null");
            Objects.requireNonNull(concept, "concept must not be null");
            Objects.requireNonNull(message, "message must not be null");
        }

        public static SubmitIssue conflict(ConceptKey concept, String message) {
            return new SubmitIssue(IssueType.CONFLICT, concept, null, null, message);
        }

        public static SubmitIssue name(ConceptKey concept, String message) {
            return new SubmitIssue(IssueType.NAME, concept, null, null, message);
        }

        public static SubmitIssue missingChangeNote(ConceptKey concept, String message) {
            return new SubmitIssue(IssueType.MISSING_CHANGE_NOTE, concept, null, null, message);
        }

        public static SubmitIssue link(ConceptKey concept, ElementKey element, String message) {
            return new SubmitIssue(IssueType.LINK, concept, element, null, message);
        }

        public static SubmitIssue validation(
                ConceptKey concept,
                ElementKey element,
                ValidationRule rule,
                String message) {
            return new SubmitIssue(
                    IssueType.VALIDATION,
                    concept,
                    element,
                    Objects.requireNonNull(rule, "rule must not be null"),
                    message
            );
        }
    }

    public record SubmitResult(
            boolean succeeded,
            List<ConceptSubmitOutcome> outcomes,
            List<SubmitIssue> issues
    ) {

        public SubmitResult {
            outcomes = List.copyOf(Objects.requireNonNull(outcomes, "outcomes must not be null"));
            issues = List.copyOf(Objects.requireNonNull(issues, "issues must not be null"));
        }

        public static SubmitResult success(List<ConceptSubmitOutcome> outcomes) {
            return new SubmitResult(true, outcomes, List.of());
        }

        public static SubmitResult failure(List<SubmitIssue> issues) {
            return new SubmitResult(false, List.of(), issues);
        }
    }

    private final ConceptDefinitionRepository repository;
    private final TransactionTemplate writeTransactionTemplate;
    private final ConceptValidator validator = new ConceptValidator();

    public ConceptVersionService(
            ConceptDefinitionRepository repository,
            PlatformTransactionManager transactionManager) {
        this.repository = repository;
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        this.writeTransactionTemplate = tx;
    }

    public SubmitResult submit(List<ConceptSubmission> submissions, boolean dryRun) {
        Objects.requireNonNull(submissions, "submissions must not be null");
        if (submissions.isEmpty()) {
            return SubmitResult.success(List.of());
        }

        if (dryRun) {
            EvaluationPlan plan = evaluate(submissions);
            if (!plan.issues().isEmpty()) {
                return SubmitResult.failure(plan.issues());
            }
            return SubmitResult.success(plan.outcomes());
        }

        SubmitResult result = writeTransactionTemplate.execute(status -> {
            EvaluationPlan plan = evaluate(submissions);
            if (!plan.issues().isEmpty()) {
                return SubmitResult.failure(plan.issues());
            }

            ConceptKey activeConcept = submissions.getFirst().conceptKey();
            try {
                Map<VersionKey, Long> writtenVersionIds = new HashMap<>();

                // Phase 1: insert new concept_definition rows and all new concept_version rows
                for (SubmissionContext ctx : plan.contexts()) {
                    if (ctx.action == VersionAction.UNCHANGED) {
                        continue;
                    }
                    activeConcept = ctx.key;
                    long conceptId = ctx.isNewConcept
                            ? repository.insertConcept(ctx.key, ctx.submission.name())
                            : ctx.existingConceptId;
                    long versionId = repository.insertVersion(
                            conceptId,
                            ctx.resolvedVersionNo,
                            ctx.resolvedDefinition.template(),
                            normalizeChangeNote(ctx.submission.changeNote())
                    );
                    writtenVersionIds.put(new VersionKey(ctx.key, ctx.resolvedVersionNo), versionId);
                }

                // Phase 2: insert elements once all target version IDs exist
                for (SubmissionContext ctx : plan.contexts()) {
                    if (ctx.action == VersionAction.UNCHANGED) {
                        continue;
                    }
                    activeConcept = ctx.key;
                    long versionId = writtenVersionIds.get(new VersionKey(ctx.key, ctx.resolvedVersionNo));
                    List<Element> elements = ctx.resolvedDefinition.elements();
                    for (int i = 0; i < elements.size(); i++) {
                        int sortOrder = i + 1;
                        Element element = elements.get(i);
                        switch (element) {
                            case DescribedElement described ->
                                    repository.insertDescribedElement(versionId, sortOrder, described);
                            case LinkedElement linked -> {
                                long childVersionId = resolveTargetVersionId(
                                        linked.childConcept(),
                                        linked.childVersion(),
                                        writtenVersionIds
                                );
                                repository.insertLinkedElement(versionId, sortOrder, linked, childVersionId);
                            }
                        }
                    }
                }

                return SubmitResult.success(plan.outcomes());
            } catch (DuplicateKeyException ex) {
                status.setRollbackOnly();
                return SubmitResult.failure(List.of(SubmitIssue.conflict(
                        activeConcept,
                        "保存概念 " + activeConcept.value() + " 时检测到并发修改冲突，整批已回滚"
                )));
            }
        });
        return Objects.requireNonNull(result, "transaction result must not be null");
    }

    private long resolveTargetVersionId(
            ConceptKey childConcept,
            int childVersionNo,
            Map<VersionKey, Long> writtenVersionIds) {
        Long inBatchId = writtenVersionIds.get(new VersionKey(childConcept, childVersionNo));
        if (inBatchId != null) {
            return inBatchId;
        }
        return repository.findVersionId(childConcept, childVersionNo)
                .orElseThrow(() -> new IllegalStateException(
                        "Target concept version not found during write: "
                                + childConcept.value() + " v" + childVersionNo
                ));
    }

    private EvaluationPlan evaluate(List<ConceptSubmission> submissions) {
        List<ConceptRecord> existingConcepts = repository.listAllConcepts();
        Map<ConceptKey, ConceptRecord> existingByKey = new LinkedHashMap<>();
        Map<String, ConceptKey> existingKeyByName = new LinkedHashMap<>();
        for (ConceptRecord record : existingConcepts) {
            existingByKey.put(record.key(), record);
            existingKeyByName.put(record.name(), record.key());
        }

        List<ConceptVersion> existingVersions = repository.listAllVersions();
        ConceptCatalog existingCatalog = ConceptCatalog.ofVersions(existingVersions);

        List<SubmitIssue> issues = new ArrayList<>();
        Map<ConceptKey, SubmissionContext> batchByKey = new LinkedHashMap<>();
        Map<String, ConceptKey> batchNewConceptNames = new LinkedHashMap<>();

        // a. 冲突 & b. 名称
        for (ConceptSubmission sub : submissions) {
            Objects.requireNonNull(sub, "submission item must not be null");
            ConceptKey key = sub.conceptKey();
            if (batchByKey.containsKey(key)) {
                issues.add(SubmitIssue.conflict(key, "同一批提交中存在重复的概念标识: " + key.value()));
                continue;
            }

            ConceptRecord existing = existingByKey.get(key);
            OptionalInt latestVerOpt = existingCatalog.latestVersionNo(key);
            boolean existsInDb = existing != null;
            boolean hasConflict = false;

            if (sub.baseVersionNo() == null) {
                if (existsInDb) {
                    String verInfo = latestVerOpt.isPresent()
                            ? "（当前最新版 v" + latestVerOpt.getAsInt() + "）"
                            : "";
                    issues.add(SubmitIssue.conflict(
                            key,
                            "概念「" + existing.name() + "」(" + key.value() + ") 已存在"
                                    + verInfo + "，不能作为新概念提交"
                    ));
                    hasConflict = true;
                }
            } else {
                if (!existsInDb || latestVerOpt.isEmpty()) {
                    issues.add(SubmitIssue.conflict(
                            key,
                            "概念 " + key.value() + " 尚未存在，不能指定 baseVersionNo (v"
                                    + sub.baseVersionNo() + ")"
                    ));
                    hasConflict = true;
                } else if (sub.baseVersionNo() != latestVerOpt.getAsInt()) {
                    issues.add(SubmitIssue.conflict(
                            key,
                            "概念「" + existing.name() + "」(" + key.value() + ") 版本冲突：基于 v"
                                    + sub.baseVersionNo() + " 提交，但当前最新版为 v" + latestVerOpt.getAsInt()
                    ));
                    hasConflict = true;
                }
            }

            if (sub.name().isBlank()) {
                issues.add(SubmitIssue.name(key, "概念 " + key.value() + " 的名称不能为空"));
            } else if (existsInDb) {
                if (!sub.name().equals(existing.name())) {
                    issues.add(SubmitIssue.name(
                            key,
                            "已有概念 " + key.value() + " 不支持修改名称：库中为「"
                                    + existing.name() + "」，提交为「" + sub.name() + "」"
                    ));
                }
            } else {
                ConceptKey existingOwner = existingKeyByName.get(sub.name());
                if (existingOwner != null) {
                    issues.add(SubmitIssue.name(
                            key,
                            "新概念 " + key.value() + " 的名称「" + sub.name()
                                    + "」与已有概念 " + existingOwner.value() + " 重名"
                    ));
                } else {
                    ConceptKey batchOwner = batchNewConceptNames.putIfAbsent(sub.name(), key);
                    if (batchOwner != null) {
                        issues.add(SubmitIssue.name(
                                key,
                                "新概念 " + key.value() + " 的名称「" + sub.name()
                                        + "」与同批新概念 " + batchOwner.value() + " 重名"
                        ));
                    }
                }
            }

            Integer latestVer = latestVerOpt.isPresent() ? latestVerOpt.getAsInt() : null;
            ConceptDefinition latestDef = latestVer != null
                    ? existingCatalog.find(key, latestVer).orElse(null)
                    : null;

            batchByKey.put(key, new SubmissionContext(
                    key,
                    sub,
                    !existsInDb,
                    hasConflict,
                    existsInDb ? existing.id() : null,
                    latestVer,
                    latestDef
            ));
        }

        // c. 无变化（与批内缺省版本号链接目标协同不动点收敛）
        resolveActionsAndTargetVersions(batchByKey);

        // d. 变更说明
        for (SubmissionContext ctx : batchByKey.values()) {
            if (!ctx.isNewConcept && !ctx.hasConflict && ctx.action == VersionAction.UPDATED) {
                if (ctx.submission.changeNote() == null || ctx.submission.changeNote().isBlank()) {
                    issues.add(SubmitIssue.missingChangeNote(
                            ctx.key,
                            "概念「" + ctx.submission.name() + "」(" + ctx.key.value()
                                    + ") 内容有变化，必须提供变更说明"
                    ));
                }
            }
        }

        // e. 链接
        Set<SuppressedLinkTarget> suppressedV6MissingTargets = new HashSet<>();
        for (SubmissionContext ctx : batchByKey.values()) {
            List<Element> resolvedElements = new ArrayList<>(ctx.submission.elements().size());
            for (SubmittedElement submittedElement : ctx.submission.elements()) {
                Objects.requireNonNull(submittedElement, "element must not be null");
                switch (submittedElement) {
                    case DescribedElement described -> resolvedElements.add(described);
                    case SubmittedLink link -> {
                        if (link.childVersion() == null) {
                            SubmissionContext targetCtx = batchByKey.get(link.childConcept());
                            if (targetCtx == null) {
                                issues.add(SubmitIssue.link(
                                        ctx.key,
                                        link.key(),
                                        "概念 " + ctx.key.value() + " 的要素「" + link.name()
                                                + "」(" + link.key().value() + ") 未指定链接版本号，且目标概念 "
                                                + link.childConcept().value() + " 不在本批提交中"
                                ));
                                suppressedV6MissingTargets.add(
                                        new SuppressedLinkTarget(ctx.key, link.childConcept(), Integer.MAX_VALUE)
                                );
                                resolvedElements.add(new LinkedElement(
                                        link.key(), link.name(), link.childConcept(), Integer.MAX_VALUE
                                ));
                            } else {
                                resolvedElements.add(new LinkedElement(
                                        link.key(), link.name(), link.childConcept(), targetCtx.resolvedVersionNo
                                ));
                                if (targetCtx.hasConflict) {
                                    suppressedV6MissingTargets.add(new SuppressedLinkTarget(
                                            ctx.key, link.childConcept(), targetCtx.resolvedVersionNo
                                    ));
                                }
                            }
                        } else {
                            int targetVer = link.childVersion();
                            if (targetVer < 1 || existingCatalog.find(link.childConcept(), targetVer).isEmpty()) {
                                issues.add(SubmitIssue.link(
                                        ctx.key,
                                        link.key(),
                                        "概念 " + ctx.key.value() + " 的要素「" + link.name()
                                                + "」(" + link.key().value() + ") 指向的概念版本不存在: "
                                                + link.childConcept().value() + " v" + targetVer
                                ));
                                int placeholderVer = targetVer >= 1 ? targetVer : Integer.MAX_VALUE;
                                suppressedV6MissingTargets.add(
                                        new SuppressedLinkTarget(ctx.key, link.childConcept(), placeholderVer)
                                );
                                resolvedElements.add(new LinkedElement(
                                        link.key(), link.name(), link.childConcept(), placeholderVer
                                ));
                            } else {
                                resolvedElements.add(new LinkedElement(
                                        link.key(), link.name(), link.childConcept(), targetVer
                                ));
                            }
                        }
                    }
                }
            }
            ctx.resolvedDefinition = new ConceptDefinition(
                    ctx.key,
                    ctx.submission.name(),
                    ctx.submission.template(),
                    resolvedElements
            );
        }

        // f. 校验：把本批结果和现有的全部版本放在一起，用 ConceptValidator 做 V1～V6 校验
        List<ConceptVersion> mergedVersions = new ArrayList<>(existingVersions);
        for (SubmissionContext ctx : batchByKey.values()) {
            if (ctx.hasConflict || ctx.action == VersionAction.UNCHANGED) {
                continue;
            }
            mergedVersions.add(ConceptVersion.of(
                    ctx.resolvedVersionNo,
                    normalizeChangeNote(ctx.submission.changeNote()),
                    ctx.resolvedDefinition
            ));
        }

        ConceptCatalog mergedCatalog = ConceptCatalog.ofVersions(mergedVersions);
        for (ValidationIssue vi : validator.validate(mergedCatalog)) {
            if (isSuppressedMissingLinkIssue(vi, suppressedV6MissingTargets)) {
                continue;
            }
            ElementKey relatedElement = resolveValidationElementKey(vi, batchByKey.get(vi.concept()));
            issues.add(SubmitIssue.validation(vi.concept(), relatedElement, vi.rule(), vi.message()));
        }

        if (!issues.isEmpty()) {
            return new EvaluationPlan(List.copyOf(batchByKey.values()), List.of(), List.copyOf(issues));
        }

        List<ConceptSubmitOutcome> outcomes = new ArrayList<>(batchByKey.size());
        for (SubmissionContext ctx : batchByKey.values()) {
            ElementDiff diff = switch (ctx.action) {
                case CREATED -> new ElementDiff(
                        ctx.resolvedDefinition.elements().stream().map(Element::key).toList(),
                        List.of(),
                        Map.of()
                );
                case UNCHANGED -> ElementDiff.empty();
                case UPDATED -> computeElementDiff(ctx.latestDefinition, ctx.resolvedDefinition);
            };
            outcomes.add(new ConceptSubmitOutcome(
                    ctx.key,
                    ctx.action,
                    ctx.resolvedVersionNo,
                    ctx.action.describe(ctx.resolvedVersionNo),
                    diff
            ));
        }

        return new EvaluationPlan(List.copyOf(batchByKey.values()), List.copyOf(outcomes), List.of());
    }

    private static void resolveActionsAndTargetVersions(Map<ConceptKey, SubmissionContext> batchByKey) {
        for (SubmissionContext ctx : batchByKey.values()) {
            if (ctx.isNewConcept || ctx.latestDefinition == null || ctx.latestVersionNo == null) {
                ctx.potentiallyUnchanged = false;
            } else {
                ctx.potentiallyUnchanged = canMatchLatestLocally(ctx, batchByKey);
            }
        }

        boolean changed = true;
        while (changed) {
            changed = false;
            for (SubmissionContext ctx : batchByKey.values()) {
                if (!ctx.potentiallyUnchanged) {
                    continue;
                }
                if (!nullVersionLinksMatchLatest(ctx, batchByKey)) {
                    ctx.potentiallyUnchanged = false;
                    changed = true;
                }
            }
        }

        for (SubmissionContext ctx : batchByKey.values()) {
            if (ctx.isNewConcept || ctx.latestVersionNo == null) {
                ctx.action = VersionAction.CREATED;
                ctx.resolvedVersionNo = 1;
            } else if (ctx.potentiallyUnchanged) {
                ctx.action = VersionAction.UNCHANGED;
                ctx.resolvedVersionNo = ctx.latestVersionNo;
            } else {
                ctx.action = VersionAction.UPDATED;
                ctx.resolvedVersionNo = ctx.latestVersionNo + 1;
            }
        }
    }

    private static boolean canMatchLatestLocally(
            SubmissionContext ctx,
            Map<ConceptKey, SubmissionContext> batchByKey) {
        ConceptDefinition latest = ctx.latestDefinition;
        ConceptSubmission sub = ctx.submission;
        if (!sub.template().equals(latest.template())) {
            return false;
        }
        List<SubmittedElement> subElements = sub.elements();
        List<Element> oldElements = latest.elements();
        if (subElements.size() != oldElements.size()) {
            return false;
        }
        for (int i = 0; i < subElements.size(); i++) {
            SubmittedElement subElem = subElements.get(i);
            Element oldElem = oldElements.get(i);
            switch (subElem) {
                case DescribedElement described -> {
                    if (!described.equals(oldElem)) {
                        return false;
                    }
                }
                case SubmittedLink link -> {
                    if (!(oldElem instanceof LinkedElement oldLink)) {
                        return false;
                    }
                    if (!link.key().equals(oldLink.key())
                            || !link.name().equals(oldLink.name())
                            || !link.childConcept().equals(oldLink.childConcept())) {
                        return false;
                    }
                    if (link.childVersion() != null) {
                        if (link.childVersion() != oldLink.childVersion()) {
                            return false;
                        }
                    } else if (!batchByKey.containsKey(link.childConcept())) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean nullVersionLinksMatchLatest(
            SubmissionContext ctx,
            Map<ConceptKey, SubmissionContext> batchByKey) {
        List<SubmittedElement> subElements = ctx.submission.elements();
        List<Element> oldElements = ctx.latestDefinition.elements();
        for (int i = 0; i < subElements.size(); i++) {
            if (subElements.get(i) instanceof SubmittedLink link && link.childVersion() == null) {
                LinkedElement oldLink = (LinkedElement) oldElements.get(i);
                SubmissionContext targetCtx = batchByKey.get(link.childConcept());
                if (targetCtx == null || targetCtx.isNewConcept || targetCtx.latestVersionNo == null) {
                    return false;
                }
                int targetTentativeVer = targetCtx.potentiallyUnchanged
                        ? targetCtx.latestVersionNo
                        : targetCtx.latestVersionNo + 1;
                if (targetTentativeVer != oldLink.childVersion()) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isSuppressedMissingLinkIssue(
            ValidationIssue issue,
            Set<SuppressedLinkTarget> suppressedTargets) {
        if (issue.rule() != ValidationRule.V6 || suppressedTargets.isEmpty()) {
            return false;
        }
        if (!issue.message().contains("指向不存在的下一层概念版本: ")) {
            return false;
        }
        ConceptKey childKey = new ConceptKey(issue.subject());
        for (SuppressedLinkTarget target : suppressedTargets) {
            if (target.ownerConcept().equals(issue.concept())
                    && target.childConcept().equals(childKey)
                    && issue.message().endsWith(childKey.value() + " v" + target.placeholderVersion())) {
                return true;
            }
        }
        return false;
    }

    private static ElementKey resolveValidationElementKey(ValidationIssue issue, SubmissionContext ctx) {
        if (ctx == null || ctx.resolvedDefinition == null || issue.subject() == null) {
            return null;
        }
        return switch (issue.rule()) {
            case V3, V4, V5 -> {
                ElementKey candidate = new ElementKey(issue.subject());
                yield ctx.resolvedDefinition.findElement(candidate).isPresent() ? candidate : null;
            }
            case V6 -> {
                if (!issue.message().contains("指向不存在的下一层概念版本: ")) {
                    yield null;
                }
                ConceptKey targetConcept = new ConceptKey(issue.subject());
                for (Element elem : ctx.resolvedDefinition.elements()) {
                    if (elem instanceof LinkedElement linked && linked.childConcept().equals(targetConcept)) {
                        yield linked.key();
                    }
                }
                yield null;
            }
            default -> null;
        };
    }

    private static ElementDiff computeElementDiff(ConceptDefinition oldDef, ConceptDefinition newDef) {
        Map<ElementKey, Element> oldByKey = new LinkedHashMap<>();
        for (Element oldElem : oldDef.elements()) {
            oldByKey.put(oldElem.key(), oldElem);
        }

        Map<ElementKey, Element> newByKey = new LinkedHashMap<>();
        for (Element newElem : newDef.elements()) {
            newByKey.put(newElem.key(), newElem);
        }

        List<ElementKey> added = new ArrayList<>();
        Map<ElementKey, List<FieldChange>> modified = new LinkedHashMap<>();
        for (Map.Entry<ElementKey, Element> entry : newByKey.entrySet()) {
            ElementKey key = entry.getKey();
            Element newElem = entry.getValue();
            Element oldElem = oldByKey.get(key);
            if (oldElem == null) {
                added.add(key);
            } else {
                List<FieldChange> fieldChanges = diffElementFields(oldElem, newElem);
                if (!fieldChanges.isEmpty()) {
                    modified.put(key, fieldChanges);
                }
            }
        }

        List<ElementKey> removed = new ArrayList<>();
        for (ElementKey oldKey : oldByKey.keySet()) {
            if (!newByKey.containsKey(oldKey)) {
                removed.add(oldKey);
            }
        }

        return new ElementDiff(added, removed, modified);
    }

    private static List<FieldChange> diffElementFields(Element oldElem, Element newElem) {
        List<FieldChange> changed = new ArrayList<>();
        if (oldElem instanceof DescribedElement oldD && newElem instanceof DescribedElement newD) {
            if (!Objects.equals(oldD.name(), newD.name())) {
                changed.add(new FieldChange("name", oldD.name(), newD.name()));
            }
            if (!Objects.equals(oldD.description(), newD.description())) {
                changed.add(new FieldChange("description", oldD.description(), newD.description()));
            }
            if (!Objects.equals(oldD.criterion(), newD.criterion())) {
                changed.add(new FieldChange("criterion", oldD.criterion(), newD.criterion()));
            }
            if (oldD.termination() != newD.termination()) {
                changed.add(new FieldChange("termination", oldD.termination().name(), newD.termination().name()));
            }
        } else if (oldElem instanceof LinkedElement oldL && newElem instanceof LinkedElement newL) {
            if (!Objects.equals(oldL.name(), newL.name())) {
                changed.add(new FieldChange("name", oldL.name(), newL.name()));
            }
            if (!Objects.equals(oldL.childConcept(), newL.childConcept())) {
                changed.add(new FieldChange(
                        "childConcept",
                        oldL.childConcept().value(),
                        newL.childConcept().value()
                ));
            }
            if (oldL.childVersion() != newL.childVersion()) {
                changed.add(new FieldChange(
                        "childVersion",
                        String.valueOf(oldL.childVersion()),
                        String.valueOf(newL.childVersion())
                ));
            }
        } else if (oldElem instanceof DescribedElement oldD && newElem instanceof LinkedElement newL) {
            changed.add(new FieldChange("kind", "DESCRIBED", "LINKED"));
            if (!Objects.equals(oldD.name(), newL.name())) {
                changed.add(new FieldChange("name", oldD.name(), newL.name()));
            }
            changed.add(new FieldChange("description", oldD.description(), null));
            changed.add(new FieldChange("criterion", oldD.criterion(), null));
            changed.add(new FieldChange("termination", oldD.termination().name(), null));
            changed.add(new FieldChange("childConcept", null, newL.childConcept().value()));
            changed.add(new FieldChange("childVersion", null, String.valueOf(newL.childVersion())));
        } else if (oldElem instanceof LinkedElement oldL && newElem instanceof DescribedElement newD) {
            changed.add(new FieldChange("kind", "LINKED", "DESCRIBED"));
            if (!Objects.equals(oldL.name(), newD.name())) {
                changed.add(new FieldChange("name", oldL.name(), newD.name()));
            }
            changed.add(new FieldChange("description", null, newD.description()));
            changed.add(new FieldChange("criterion", null, newD.criterion()));
            changed.add(new FieldChange("termination", null, newD.termination().name()));
            changed.add(new FieldChange("childConcept", oldL.childConcept().value(), null));
            changed.add(new FieldChange("childVersion", String.valueOf(oldL.childVersion()), null));
        }
        return List.copyOf(changed);
    }

    private static String normalizeChangeNote(String changeNote) {
        if (changeNote == null) {
            return null;
        }
        String trimmed = changeNote.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private record VersionKey(ConceptKey concept, int versionNo) {
    }

    private record SuppressedLinkTarget(ConceptKey ownerConcept, ConceptKey childConcept, int placeholderVersion) {
    }

    private record EvaluationPlan(
            List<SubmissionContext> contexts,
            List<ConceptSubmitOutcome> outcomes,
            List<SubmitIssue> issues
    ) {
    }

    private static final class SubmissionContext {
        final ConceptKey key;
        final ConceptSubmission submission;
        final boolean isNewConcept;
        final boolean hasConflict;
        final Long existingConceptId;
        final Integer latestVersionNo;
        final ConceptDefinition latestDefinition;

        boolean potentiallyUnchanged;
        VersionAction action;
        int resolvedVersionNo;
        ConceptDefinition resolvedDefinition;

        SubmissionContext(
                ConceptKey key,
                ConceptSubmission submission,
                boolean isNewConcept,
                boolean hasConflict,
                Long existingConceptId,
                Integer latestVersionNo,
                ConceptDefinition latestDefinition) {
            this.key = key;
            this.submission = submission;
            this.isNewConcept = isNewConcept;
            this.hasConflict = hasConflict;
            this.existingConceptId = existingConceptId;
            this.latestVersionNo = latestVersionNo;
            this.latestDefinition = latestDefinition;
        }
    }
}
