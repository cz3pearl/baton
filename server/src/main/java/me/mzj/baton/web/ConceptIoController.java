package me.mzj.baton.web;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import me.mzj.baton.concept.io.ConceptExportService;
import me.mzj.baton.concept.io.ConceptImportService;
import me.mzj.baton.concept.io.ConceptImportService.ConceptImportResult;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/concept-io")
public class ConceptIoController {

    public record ConceptImportRequest(String text) {
    }

    private static final MediaType APPLICATION_JSON_UTF8 =
            new MediaType("application", "json", StandardCharsets.UTF_8);
    private static final MediaType TEXT_PLAIN_UTF8 =
            new MediaType("text", "plain", StandardCharsets.UTF_8);

    private final ConceptExportService conceptExportService;
    private final ConceptImportService conceptImportService;

    public ConceptIoController(
            ConceptExportService conceptExportService,
            ConceptImportService conceptImportService) {
        this.conceptExportService = conceptExportService;
        this.conceptImportService = conceptImportService;
    }

    @GetMapping("/export")
    public ResponseEntity<String> exportConcepts(
            @RequestParam(name = "concept", required = false) String concept) {
        String json = conceptExportService.exportJson(concept);
        String filename = buildExportFilename(concept);
        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(filename)
                .build();

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .contentType(APPLICATION_JSON_UTF8)
                .body(json);
    }

    @GetMapping("/ai-pack")
    public ResponseEntity<String> exportAiPack(
            @RequestParam(name = "concept", required = false) String concept) {
        String pack = conceptExportService.buildAiPromptPack(concept);
        return ResponseEntity.ok()
                .contentType(TEXT_PLAIN_UTF8)
                .body(pack);
    }

    @PostMapping("/import/preview")
    public ResponseEntity<ConceptImportResult> previewImport(
            @RequestBody(required = false) ConceptImportRequest request) {
        String rawText = request != null ? request.text() : null;
        ConceptImportResult result = conceptImportService.preview(rawText);
        return ResponseEntity.ok()
                .contentType(APPLICATION_JSON_UTF8)
                .body(result);
    }

    @PostMapping("/import")
    public ResponseEntity<ConceptImportResult> confirmImport(
            @RequestBody(required = false) ConceptImportRequest request) {
        String rawText = request != null ? request.text() : null;
        ConceptImportResult result = conceptImportService.confirmImport(rawText);
        if (result.succeeded()) {
            return ResponseEntity.ok()
                    .contentType(APPLICATION_JSON_UTF8)
                    .body(result);
        }
        HttpStatus failureStatus = result.hasOnlyConflictIssues()
                ? HttpStatus.CONFLICT
                : HttpStatus.BAD_REQUEST;
        return ResponseEntity.status(failureStatus)
                .contentType(APPLICATION_JSON_UTF8)
                .body(result);
    }

    private static String buildExportFilename(String concept) {
        String datePart = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);
        if (concept == null || concept.isBlank()) {
            return "baton-concepts-" + datePart + ".json";
        }
        String safeKey = concept.trim().replaceAll("[^a-zA-Z0-9_-]", "_");
        return "baton-concepts-" + safeKey + "-" + datePart + ".json";
    }
}
