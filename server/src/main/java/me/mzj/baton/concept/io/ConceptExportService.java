package me.mzj.baton.concept.io;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import me.mzj.baton.concept.ConceptDefinition;
import me.mzj.baton.concept.ConceptDefinitionRepository;
import me.mzj.baton.concept.ConceptKey;
import me.mzj.baton.concept.ConceptVersion;
import me.mzj.baton.concept.DescribedElement;
import me.mzj.baton.concept.Element;
import me.mzj.baton.concept.LinkedElement;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

@Service
public class ConceptExportService {

    public static final String INSTRUCTIONS_RESOURCE_PATH = "concept/ai-instructions.txt";
    public static final String PROMPT_DEFINITIONS_HEADER = "当前的概念定义如下：";
    public static final String PROMPT_USER_REQUEST_LINE = "我的要求：（在这里写下你想让 AI 做什么）";

    private final ConceptDefinitionRepository repository;
    private final ObjectWriter prettyJsonWriter;
    private final String instructionsText;

    public ConceptExportService(ConceptDefinitionRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.prettyJsonWriter = buildPrettyWriter(objectMapper);
        this.instructionsText = loadInstructionsFromClasspath();
    }

    public String instructions() {
        return instructionsText;
    }

    public ConceptPackage buildExportPackage(String rawConceptKey) {
        Map<ConceptKey, ConceptVersion> latestByConcept = loadLatestVersionsByConcept();
        List<ConceptVersion> selectedVersions;

        if (rawConceptKey == null || rawConceptKey.isBlank()) {
            selectedVersions = List.copyOf(latestByConcept.values());
        } else {
            ConceptKey rootKey = new ConceptKey(rawConceptKey.trim());
            if (!latestByConcept.containsKey(rootKey)) {
                throw new NoSuchElementException("概念不存在: " + rootKey.value());
            }
            Set<ConceptKey> visited = new LinkedHashSet<>();
            List<ConceptVersion> collected = new ArrayList<>();
            collectReachableLatestVersions(rootKey, latestByConcept, visited, collected);
            selectedVersions = List.copyOf(collected);
        }

        List<ConceptEntry> entries = selectedVersions.stream()
                .map(ConceptExportService::toConceptEntry)
                .toList();

        String exportedAt = OffsetDateTime.now()
                .truncatedTo(ChronoUnit.SECONDS)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);

        return new ConceptPackage(
                ConceptPackage.FORMAT_V1,
                exportedAt,
                instructionsText,
                entries
        );
    }

    public String exportJson(String rawConceptKey) {
        ConceptPackage pkg = buildExportPackage(rawConceptKey);
        try {
            return prettyJsonWriter.writeValueAsString(pkg);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("序列化概念导出 JSON 失败", ex);
        }
    }

    public String buildAiPromptPack(String rawConceptKey) {
        String exportedJson = exportJson(rawConceptKey);
        return instructionsText
                + "\n\n"
                + PROMPT_DEFINITIONS_HEADER
                + "\n\n```json\n"
                + exportedJson
                + "\n```\n\n"
                + PROMPT_USER_REQUEST_LINE;
    }

    private Map<ConceptKey, ConceptVersion> loadLatestVersionsByConcept() {
        List<ConceptVersion> allVersions = repository.listAllVersions();
        Map<ConceptKey, ConceptVersion> latestByConcept = new LinkedHashMap<>();
        for (ConceptVersion version : allVersions) {
            ConceptVersion existing = latestByConcept.get(version.concept());
            if (existing == null || version.versionNo() > existing.versionNo()) {
                latestByConcept.put(version.concept(), version);
            }
        }
        return latestByConcept;
    }

    private static void collectReachableLatestVersions(
            ConceptKey currentKey,
            Map<ConceptKey, ConceptVersion> latestByConcept,
            Set<ConceptKey> visited,
            List<ConceptVersion> collected) {
        if (!visited.add(currentKey)) {
            return;
        }
        ConceptVersion latest = latestByConcept.get(currentKey);
        if (latest == null) {
            return;
        }
        collected.add(latest);
        for (Element element : latest.content().elements()) {
            if (element instanceof LinkedElement linked) {
                collectReachableLatestVersions(linked.childConcept(), latestByConcept, visited, collected);
            }
        }
    }

    private static ConceptEntry toConceptEntry(ConceptVersion version) {
        ConceptDefinition content = version.content();
        List<ElementEntry> elementEntries = content.elements().stream()
                .map(ConceptExportService::toElementEntry)
                .toList();
        return new ConceptEntry(
                version.concept().value(),
                content.name(),
                version.versionNo(),
                "",
                content.template(),
                content.renderSentence(),
                elementEntries
        );
    }

    private static ElementEntry toElementEntry(Element element) {
        return switch (element) {
            case DescribedElement described -> DescribedElementEntry.from(described);
            case LinkedElement linked -> LinkedElementEntry.from(linked);
        };
    }

    private static ObjectWriter buildPrettyWriter(ObjectMapper objectMapper) {
        DefaultPrettyPrinter printer = new DefaultPrettyPrinter(
                Separators.createDefaultInstance()
                        .withObjectFieldValueSpacing(Separators.Spacing.AFTER)
        );
        DefaultIndenter indenter = new DefaultIndenter("  ", "\n");
        printer.indentObjectsWith(indenter);
        printer.indentArraysWith(indenter);
        return objectMapper.writer(printer);
    }

    private static String loadInstructionsFromClasspath() {
        ClassPathResource resource = new ClassPathResource(INSTRUCTIONS_RESOURCE_PATH);
        try {
            return resource.getContentAsString(StandardCharsets.UTF_8)
                    .replace("\r\n", "\n")
                    .stripTrailing();
        } catch (IOException ex) {
            throw new UncheckedIOException("无法读取外部 AI 说明资源文件: " + INSTRUCTIONS_RESOURCE_PATH, ex);
        }
    }
}
