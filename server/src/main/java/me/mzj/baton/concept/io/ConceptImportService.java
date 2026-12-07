package me.mzj.baton.concept.io;

import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import me.mzj.baton.concept.ConceptCatalog;
import me.mzj.baton.concept.ConceptDefinitionRepository;
import me.mzj.baton.concept.ConceptDefinitionRepository.ConceptRecord;
import me.mzj.baton.concept.ConceptKey;
import me.mzj.baton.concept.ConceptSubmission;
import me.mzj.baton.concept.ConceptVersionService;
import me.mzj.baton.concept.ConceptVersionService.ConceptSubmitOutcome;
import me.mzj.baton.concept.ConceptVersionService.FieldChange;
import me.mzj.baton.concept.ConceptVersionService.IssueType;
import me.mzj.baton.concept.ConceptVersionService.SubmitIssue;
import me.mzj.baton.concept.ConceptVersionService.SubmitResult;
import me.mzj.baton.concept.DescribedElement;
import me.mzj.baton.concept.ElementKey;
import me.mzj.baton.concept.SubmittedElement;
import me.mzj.baton.concept.SubmittedLink;
import me.mzj.baton.concept.TerminationStatus;
import me.mzj.baton.concept.ValidationRule;
import org.springframework.stereotype.Service;

@Service
public class ConceptImportService {

    public static final String ISSUES_TEXT_HEADER = "导入校验发现以下问题，请修正后重新输出完整的 JSON：";
    public static final String TYPE_FORMAT = "FORMAT";
    public static final String TYPE_MISSING_BASE_VERSION = "MISSING_BASE_VERSION";

    private static final Pattern KEY_PATTERN = Pattern.compile("^[a-z][a-z0-9_]*$");
    private static final Pattern JSON_CODE_FENCE_OPEN =
            Pattern.compile("(?im)(`{3,})[ \\t]*json[ \\t]*\\r?\\n");
    private static final Set<String> VALID_TERMINATIONS = Arrays.stream(TerminationStatus.values())
            .map(Enum::name)
            .collect(Collectors.toUnmodifiableSet());

    public record ModifiedElementView(
            String elementKey,
            String elementName,
            List<FieldChange> changes
    ) {

        public ModifiedElementView {
            changes = changes != null ? List.copyOf(changes) : List.of();
        }
    }

    public record ConceptImportOutcomeView(
            String conceptKey,
            String name,
            String action,
            int versionNo,
            String summary,
            List<String> addedElements,
            List<String> removedElements,
            List<ModifiedElementView> modifiedElements
    ) {

        public ConceptImportOutcomeView {
            addedElements = addedElements != null ? List.copyOf(addedElements) : List.of();
            removedElements = removedElements != null ? List.copyOf(removedElements) : List.of();
            modifiedElements = modifiedElements != null ? List.copyOf(modifiedElements) : List.of();
        }
    }

    public record ImportIssueView(
            String type,
            String typeLabel,
            String location,
            String conceptKey,
            String elementKey,
            String rule,
            String message
    ) {
    }

    public record ConceptImportResult(
            boolean succeeded,
            List<ConceptImportOutcomeView> outcomes,
            List<ImportIssueView> issues,
            String issuesText
    ) {

        public ConceptImportResult {
            outcomes = outcomes != null ? List.copyOf(outcomes) : List.of();
            issues = issues != null ? List.copyOf(issues) : List.of();
        }

        public static ConceptImportResult success(List<ConceptImportOutcomeView> outcomes) {
            return new ConceptImportResult(true, outcomes, List.of(), "");
        }

        public static ConceptImportResult failure(List<ImportIssueView> issues) {
            return new ConceptImportResult(false, List.of(), issues, formatIssuesText(issues));
        }

        public boolean hasOnlyConflictIssues() {
            return !succeeded
                    && !issues.isEmpty()
                    && issues.stream().allMatch(i -> IssueType.CONFLICT.name().equals(i.type()));
        }
    }

    private final ConceptDefinitionRepository repository;
    private final ConceptVersionService versionService;
    private final ObjectMapper importMapper;

    public ConceptImportService(
            ConceptDefinitionRepository repository,
            ConceptVersionService versionService,
            ObjectMapper objectMapper) {
        this.repository = repository;
        this.versionService = versionService;
        this.importMapper = objectMapper.copy()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    public ConceptImportResult preview(String rawText) {
        return executeImport(rawText, true);
    }

    public ConceptImportResult confirmImport(String rawText) {
        return executeImport(rawText, false);
    }

    private ConceptImportResult executeImport(String rawText, boolean dryRun) {
        if (rawText == null || rawText.isBlank()) {
            return ConceptImportResult.failure(List.of(
                    formatIssue("$", null, null, "导入内容不能为空")
            ));
        }

        ExtractedJson extracted = extractJsonPayload(rawText);
        if (extracted.issue() != null) {
            return ConceptImportResult.failure(List.of(extracted.issue()));
        }

        JsonNode root;
        try {
            root = importMapper.readTree(extracted.json());
        } catch (JsonProcessingException ex) {
            return ConceptImportResult.failure(List.of(buildJsonSyntaxIssue(ex)));
        }

        List<ImportIssueView> structuralIssues = validateJsonStructure(root);
        if (!structuralIssues.isEmpty()) {
            return ConceptImportResult.failure(structuralIssues);
        }

        ConceptPackage pkg;
        try {
            pkg = importMapper.treeToValue(root, ConceptPackage.class);
        } catch (JsonProcessingException ex) {
            return ConceptImportResult.failure(List.of(buildJsonSyntaxIssue(ex)));
        }

        ParsedBatch batch = toSubmissionsWithIndexMetadata(pkg);
        SubmitResult submitResult = versionService.submit(batch.submissions(), dryRun);

        if (!submitResult.succeeded()) {
            List<ImportIssueView> mappedIssues = submitResult.issues().stream()
                    .map(issue -> mapSubmitIssue(issue, batch))
                    .toList();
            return ConceptImportResult.failure(mappedIssues);
        }

        List<ConceptImportOutcomeView> outcomeViews = submitResult.outcomes().stream()
                .map(outcome -> toOutcomeView(outcome, batch))
                .toList();
        return ConceptImportResult.success(outcomeViews);
    }

    static ExtractedJson extractJsonPayload(String rawText) {
        Matcher fenceMatcher = JSON_CODE_FENCE_OPEN.matcher(rawText);
        if (fenceMatcher.find()) {
            String ticks = fenceMatcher.group(1);
            int contentStart = fenceMatcher.end();
            Pattern closePattern = Pattern.compile("(?m)^[ \\t]*" + Pattern.quote(ticks) + "[ \\t]*\\r?$");
            Matcher closeMatcher = closePattern.matcher(rawText);
            if (closeMatcher.find(contentStart)) {
                String block = rawText.substring(contentStart, closeMatcher.start()).trim();
                if (block.isEmpty()) {
                    return ExtractedJson.error(formatIssue("$", null, null, "json 代码块内容为空"));
                }
                return ExtractedJson.ok(block);
            }
            // Unclosed ```json code block -> pass remainder to JSON parser so incomplete JSON is reported accurately
            String unclosedBlock = rawText.substring(contentStart).trim();
            if (unclosedBlock.isEmpty()) {
                return ExtractedJson.error(formatIssue("$", null, null, "json 代码块未闭合且内容为空"));
            }
            return ExtractedJson.ok(unclosedBlock);
        }

        int firstBrace = rawText.indexOf('{');
        if (firstBrace < 0) {
            return ExtractedJson.error(formatIssue("$", null, null, "未找到 JSON 内容（既无 json 代码块，也无 '{'）"));
        }

        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        int matchedEnd = -1;

        for (int i = firstBrace; i < rawText.length(); i++) {
            char c = rawText.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
            } else {
                if (c == '"') {
                    inString = true;
                } else if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        matchedEnd = i;
                        break;
                    }
                }
            }
        }

        if (matchedEnd < 0) {
            return ExtractedJson.error(formatIssue("$", null, null, "JSON 不完整：括号或字符串未闭合"));
        }
        return ExtractedJson.ok(rawText.substring(firstBrace, matchedEnd + 1));
    }

    private List<ImportIssueView> validateJsonStructure(JsonNode root) {
        List<ImportIssueView> issues = new ArrayList<>();
        if (root == null || !root.isObject()) {
            issues.add(formatIssue("$", null, null, "顶层 JSON 必须是对象"));
            return issues;
        }

        JsonNode formatNode = root.get("format");
        if (formatNode == null || formatNode.isNull() || !formatNode.isTextual()) {
            issues.add(formatIssue("format", null, null, "缺少 format 字段，必须为 \"baton-concepts/1\""));
        } else if (!ConceptPackage.FORMAT_V1.equals(formatNode.asText())) {
            issues.add(formatIssue(
                    "format",
                    null,
                    null,
                    "format 不正确：当前为 \"" + formatNode.asText() + "\"，必须为 \"baton-concepts/1\""
            ));
        }

        JsonNode conceptsNode = root.get("concepts");
        if (conceptsNode == null || !conceptsNode.isArray()) {
            issues.add(formatIssue("concepts", null, null, "concepts 字段必须是数组"));
            return issues;
        }
        if (conceptsNode.isEmpty()) {
            issues.add(formatIssue("concepts", null, null, "concepts 数组不能为空"));
            return issues;
        }

        Map<ConceptKey, ConceptRecord> existingByKey = new LinkedHashMap<>();
        for (ConceptRecord rec : repository.listAllConcepts()) {
            existingByKey.put(rec.key(), rec);
        }
        ConceptCatalog existingCatalog = repository.loadCatalog();

        for (int i = 0; i < conceptsNode.size(); i++) {
            JsonNode cNode = conceptsNode.get(i);
            if (!cNode.isObject()) {
                issues.add(formatIssue("concepts[" + i + "]", null, null, "概念项必须是 JSON 对象"));
                continue;
            }

            JsonNode keyNode = cNode.get("key");
            String cKey = (keyNode != null && keyNode.isTextual()) ? keyNode.asText().trim() : null;
            boolean hasConceptKey = cKey != null && !cKey.isEmpty();
            String cLoc = hasConceptKey ? "concepts[" + i + "](" + cKey + ")" : "concepts[" + i + "]";
            String validConceptKey = hasConceptKey ? cKey : null;

            if (!hasConceptKey) {
                issues.add(formatIssue(cLoc + ".key", null, null, "概念 key 不能为空且必须是字符串"));
            } else if (!KEY_PATTERN.matcher(cKey).matches()) {
                issues.add(formatIssue(
                        cLoc + ".key",
                        cKey,
                        null,
                        "概念 key 格式非法: \"" + cKey + "\"（只能用小写字母、数字、下划线，并以小写字母开头）"
                ));
            }

            JsonNode nameNode = cNode.get("name");
            if (nameNode == null || !nameNode.isTextual() || nameNode.asText().isBlank()) {
                issues.add(formatIssue(cLoc + ".name", validConceptKey, null, "概念 name 不能为空且必须是字符串"));
            }

            JsonNode baseVerNode = cNode.get("baseVersion");
            if (baseVerNode == null || baseVerNode.isNull()) {
                if (hasConceptKey) {
                    ConceptRecord existing = existingByKey.get(new ConceptKey(cKey));
                    if (existing != null) {
                        OptionalInt latestOpt = existingCatalog.latestVersionNo(existing.key());
                        String latestHint = latestOpt.isPresent()
                                ? "（库中当前最新版为 v" + latestOpt.getAsInt() + "）"
                                : "";
                        issues.add(new ImportIssueView(
                                TYPE_MISSING_BASE_VERSION,
                                "缺少 baseVersion",
                                cLoc + ".baseVersion",
                                cKey,
                                null,
                                null,
                                "概念「" + existing.name() + "」(" + cKey + ") 在库中已存在"
                                        + latestHint + "，必须填写 baseVersion"
                        ));
                    }
                }
            } else if (!baseVerNode.isIntegralNumber()
                    || !baseVerNode.canConvertToInt()
                    || baseVerNode.intValue() < 1) {
                issues.add(formatIssue(
                        cLoc + ".baseVersion",
                        validConceptKey,
                        null,
                        "baseVersion 取值非法: " + baseVerNode + "（已有概念填正整数版本号，新增概念填 null）"
                ));
            }

            JsonNode noteNode = cNode.get("changeNote");
            if (noteNode != null && !noteNode.isNull() && !noteNode.isTextual()) {
                issues.add(formatIssue(cLoc + ".changeNote", validConceptKey, null, "changeNote 必须是字符串或 null"));
            }

            JsonNode templateNode = cNode.get("template");
            if (templateNode == null || !templateNode.isTextual()) {
                issues.add(formatIssue(cLoc + ".template", validConceptKey, null, "template 不能为空且必须是字符串"));
            }

            JsonNode elementsNode = cNode.get("elements");
            if (elementsNode == null || !elementsNode.isArray()) {
                issues.add(formatIssue(cLoc + ".elements", validConceptKey, null, "elements 字段必须是数组"));
                continue;
            }

            for (int j = 0; j < elementsNode.size(); j++) {
                JsonNode eNode = elementsNode.get(j);
                if (!eNode.isObject()) {
                    issues.add(formatIssue(
                            cLoc + ".elements[" + j + "]",
                            validConceptKey,
                            null,
                            "要素项必须是 JSON 对象"
                    ));
                    continue;
                }

                JsonNode eKeyNode = eNode.get("key");
                String eKey = (eKeyNode != null && eKeyNode.isTextual()) ? eKeyNode.asText().trim() : null;
                boolean hasElemKey = eKey != null && !eKey.isEmpty();
                String eLoc = hasElemKey
                        ? cLoc + ".elements[" + j + "](" + eKey + ")"
                        : cLoc + ".elements[" + j + "]";
                String validElemKey = hasElemKey ? eKey : null;

                if (!hasElemKey) {
                    issues.add(formatIssue(eLoc + ".key", validConceptKey, null, "要素 key 不能为空且必须是字符串"));
                } else if (!KEY_PATTERN.matcher(eKey).matches()) {
                    issues.add(formatIssue(
                            eLoc + ".key",
                            validConceptKey,
                            eKey,
                            "要素 key 格式非法: \"" + eKey + "\"（只能用小写字母、数字、下划线，并以小写字母开头）"
                    ));
                }

                JsonNode eNameNode = eNode.get("name");
                if (eNameNode == null || !eNameNode.isTextual() || eNameNode.asText().isBlank()) {
                    issues.add(formatIssue(
                            eLoc + ".name",
                            validConceptKey,
                            validElemKey,
                            "要素 name 不能为空且必须是字符串"
                    ));
                }

                JsonNode kindNode = eNode.get("kind");
                String kind = (kindNode != null && kindNode.isTextual()) ? kindNode.asText() : null;
                if (kind == null
                        || (!ElementEntry.KIND_DESCRIBED.equals(kind)
                        && !ElementEntry.KIND_LINKED.equals(kind))) {
                    issues.add(formatIssue(
                            eLoc + ".kind",
                            validConceptKey,
                            validElemKey,
                            "kind 取值非法: " + (kindNode != null ? kindNode.toString() : "null")
                                    + "（仅允许 DESCRIBED 或 LINKED）"
                    ));
                    continue;
                }

                if (ElementEntry.KIND_DESCRIBED.equals(kind)) {
                    JsonNode descNode = eNode.get("description");
                    if (descNode == null || !descNode.isTextual()) {
                        issues.add(formatIssue(
                                eLoc + ".description",
                                validConceptKey,
                                validElemKey,
                                "DESCRIBED 要素的 description 不能为空且必须是字符串"
                        ));
                    }
                    JsonNode critNode = eNode.get("criterion");
                    if (critNode == null || !critNode.isTextual()) {
                        issues.add(formatIssue(
                                eLoc + ".criterion",
                                validConceptKey,
                                validElemKey,
                                "DESCRIBED 要素的 criterion 不能为空且必须是字符串"
                        ));
                    }
                    JsonNode termNode = eNode.get("termination");
                    if (termNode == null
                            || !termNode.isTextual()
                            || !VALID_TERMINATIONS.contains(termNode.asText())) {
                        issues.add(formatIssue(
                                eLoc + ".termination",
                                validConceptKey,
                                validElemKey,
                                "termination 取值非法: " + (termNode != null ? termNode.toString() : "null")
                                        + "（仅允许 LEAF、SPLIT、DEFERRED、UNDECIDED）"
                        ));
                    }
                    if (eNode.hasNonNull("child")) {
                        issues.add(formatIssue(
                                eLoc + ".child",
                                validConceptKey,
                                validElemKey,
                                "DESCRIBED 要素不能包含 child 字段"
                        ));
                    }
                } else {
                    JsonNode childNode = eNode.get("child");
                    if (childNode == null || !childNode.isObject()) {
                        issues.add(formatIssue(
                                eLoc + ".child",
                                validConceptKey,
                                validElemKey,
                                "LINKED 要素必须包含对象类型的 child 字段"
                        ));
                    } else {
                        JsonNode childConceptNode = childNode.get("concept");
                        if (childConceptNode == null
                                || !childConceptNode.isTextual()
                                || childConceptNode.asText().isBlank()) {
                            issues.add(formatIssue(
                                    eLoc + ".child.concept",
                                    validConceptKey,
                                    validElemKey,
                                    "LINKED 要素的 child.concept 不能为空且必须是字符串"
                            ));
                        } else if (!KEY_PATTERN.matcher(childConceptNode.asText().trim()).matches()) {
                            issues.add(formatIssue(
                                    eLoc + ".child.concept",
                                    validConceptKey,
                                    validElemKey,
                                    "child.concept 格式非法: \"" + childConceptNode.asText().trim()
                                            + "\"（只能用小写字母、数字、下划线，并以小写字母开头）"
                            ));
                        }
                        JsonNode childVerNode = childNode.get("version");
                        if (childVerNode != null && !childVerNode.isNull()) {
                            if (!childVerNode.isIntegralNumber()
                                    || !childVerNode.canConvertToInt()
                                    || childVerNode.intValue() < 1) {
                                issues.add(formatIssue(
                                        eLoc + ".child.version",
                                        validConceptKey,
                                        validElemKey,
                                        "child.version 取值非法: " + childVerNode + "（须为正整数版本号或不写）"
                                ));
                            }
                        }
                    }
                    for (String forbidden : List.of("description", "criterion", "termination")) {
                        if (eNode.hasNonNull(forbidden)) {
                            issues.add(formatIssue(
                                    eLoc + "." + forbidden,
                                    validConceptKey,
                                    validElemKey,
                                    "LINKED 要素不能包含 " + forbidden + " 字段"
                            ));
                        }
                    }
                }
            }
        }

        return issues;
    }

    private static ParsedBatch toSubmissionsWithIndexMetadata(ConceptPackage pkg) {
        List<ConceptSubmission> submissions = new ArrayList<>(pkg.concepts().size());
        Map<ConceptKey, Integer> conceptIndices = new LinkedHashMap<>();
        Map<ConceptKey, String> conceptNames = new LinkedHashMap<>();
        Map<ConceptElementPair, Integer> elementIndices = new LinkedHashMap<>();
        Map<ConceptElementPair, String> elementNames = new LinkedHashMap<>();

        List<ConceptEntry> entries = pkg.concepts();
        for (int i = 0; i < entries.size(); i++) {
            ConceptEntry entry = entries.get(i);
            ConceptKey conceptKey = new ConceptKey(entry.key().trim());
            conceptIndices.putIfAbsent(conceptKey, i);
            conceptNames.putIfAbsent(conceptKey, entry.name());

            List<SubmittedElement> submittedElements = new ArrayList<>(entry.elements().size());
            List<ElementEntry> elemEntries = entry.elements();
            for (int j = 0; j < elemEntries.size(); j++) {
                ElementEntry elemEntry = elemEntries.get(j);
                ElementKey elemKey = new ElementKey(elemEntry.key().trim());
                ConceptElementPair pair = new ConceptElementPair(conceptKey, elemKey);
                elementIndices.putIfAbsent(pair, j);
                elementNames.putIfAbsent(pair, elemEntry.name());

                switch (elemEntry) {
                    case DescribedElementEntry d -> submittedElements.add(new DescribedElement(
                            elemKey,
                            d.name(),
                            d.description(),
                            d.criterion(),
                            d.termination()
                    ));
                    case LinkedElementEntry l -> submittedElements.add(new SubmittedLink(
                            elemKey,
                            l.name(),
                            new ConceptKey(l.child().concept().trim()),
                            l.child().version()
                    ));
                }
            }

            submissions.add(new ConceptSubmission(
                    conceptKey,
                    entry.name(),
                    entry.baseVersion(),
                    entry.changeNote(),
                    entry.template(),
                    submittedElements
            ));
        }

        return new ParsedBatch(submissions, conceptIndices, conceptNames, elementIndices, elementNames);
    }

    private static ImportIssueView mapSubmitIssue(SubmitIssue issue, ParsedBatch batch) {
        ConceptKey cKey = issue.concept();
        ElementKey eKey = issue.element();
        Integer cIdx = batch.conceptIndices().get(cKey);
        String cPrefix = cIdx != null
                ? "concepts[" + cIdx + "](" + cKey.value() + ")"
                : cKey.value();

        String location;
        if (eKey != null) {
            Integer eIdx = batch.elementIndices().get(new ConceptElementPair(cKey, eKey));
            String ePrefix = eIdx != null
                    ? cPrefix + ".elements[" + eIdx + "](" + eKey.value() + ")"
                    : cPrefix + "." + eKey.value();
            location = issue.type() == IssueType.LINK ? ePrefix + ".child" : ePrefix;
        } else {
            location = switch (issue.type()) {
                case CONFLICT -> cPrefix + ".baseVersion";
                case NAME -> cPrefix + ".name";
                case MISSING_CHANGE_NOTE -> cPrefix + ".changeNote";
                case VALIDATION -> {
                    if (issue.rule() == ValidationRule.V1) {
                        yield cPrefix + ".elements";
                    } else if (issue.rule() == ValidationRule.V2) {
                        yield cPrefix + ".template";
                    }
                    yield cPrefix;
                }
                case LINK -> cPrefix;
            };
        }

        String ruleCode = issue.rule() != null ? issue.rule().code() : null;
        String typeLabel = (issue.type() == IssueType.VALIDATION && ruleCode != null)
                ? "校验 " + ruleCode
                : issue.type().label();

        return new ImportIssueView(
                issue.type().name(),
                typeLabel,
                location,
                cKey.value(),
                eKey != null ? eKey.value() : null,
                ruleCode,
                issue.message()
        );
    }

    private static ConceptImportOutcomeView toOutcomeView(ConceptSubmitOutcome outcome, ParsedBatch batch) {
        ConceptKey cKey = outcome.concept();
        String name = batch.conceptNames().getOrDefault(cKey, cKey.value());
        List<String> added = outcome.elementDiff().added().stream().map(ElementKey::value).toList();
        List<String> removed = outcome.elementDiff().removed().stream().map(ElementKey::value).toList();

        List<ModifiedElementView> modified = new ArrayList<>();
        for (Map.Entry<ElementKey, List<FieldChange>> modEntry : outcome.elementDiff().modified().entrySet()) {
            ElementKey elemKey = modEntry.getKey();
            String elemName = batch.elementNames().getOrDefault(
                    new ConceptElementPair(cKey, elemKey),
                    elemKey.value()
            );
            modified.add(new ModifiedElementView(elemKey.value(), elemName, modEntry.getValue()));
        }

        return new ConceptImportOutcomeView(
                cKey.value(),
                name,
                outcome.action().name(),
                outcome.versionNo(),
                outcome.summary(),
                added,
                removed,
                modified
        );
    }

    private static ImportIssueView buildJsonSyntaxIssue(JsonProcessingException ex) {
        JsonLocation loc = ex.getLocation();
        String location = loc != null
                ? "JSON(行 " + loc.getLineNr() + ", 列 " + loc.getColumnNr() + ")"
                : "$";
        String msg = ex.getOriginalMessage() != null ? ex.getOriginalMessage() : ex.getMessage();
        return formatIssue(location, null, null, "JSON 解析失败或不完整: " + msg);
    }

    private static ImportIssueView formatIssue(
            String location,
            String conceptKey,
            String elementKey,
            String message) {
        return new ImportIssueView(TYPE_FORMAT, "格式", location, conceptKey, elementKey, null, message);
    }

    private static String formatIssuesText(List<ImportIssueView> issues) {
        if (issues == null || issues.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(ISSUES_TEXT_HEADER);
        for (int i = 0; i < issues.size(); i++) {
            ImportIssueView issue = issues.get(i);
            sb.append('\n')
                    .append(i + 1)
                    .append(". [")
                    .append(issue.typeLabel())
                    .append("] ")
                    .append(issue.location())
                    .append("：")
                    .append(issue.message());
        }
        return sb.toString();
    }

    record ExtractedJson(String json, ImportIssueView issue) {
        static ExtractedJson ok(String json) {
            return new ExtractedJson(json, null);
        }

        static ExtractedJson error(ImportIssueView issue) {
            return new ExtractedJson(null, issue);
        }
    }

    private record ConceptElementPair(ConceptKey concept, ElementKey element) {
    }

    private record ParsedBatch(
            List<ConceptSubmission> submissions,
            Map<ConceptKey, Integer> conceptIndices,
            Map<ConceptKey, String> conceptNames,
            Map<ConceptElementPair, Integer> elementIndices,
            Map<ConceptElementPair, String> elementNames
    ) {
    }
}
