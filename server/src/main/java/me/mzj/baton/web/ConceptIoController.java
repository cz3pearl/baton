package me.mzj.baton.web;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import me.mzj.baton.concept.io.ConceptExportService;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/concept-io")
public class ConceptIoController {

    private static final MediaType APPLICATION_JSON_UTF8 =
            new MediaType("application", "json", StandardCharsets.UTF_8);
    private static final MediaType TEXT_PLAIN_UTF8 =
            new MediaType("text", "plain", StandardCharsets.UTF_8);

    private final ConceptExportService conceptExportService;

    public ConceptIoController(ConceptExportService conceptExportService) {
        this.conceptExportService = conceptExportService;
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

    private static String buildExportFilename(String concept) {
        String datePart = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);
        if (concept == null || concept.isBlank()) {
            return "baton-concepts-" + datePart + ".json";
        }
        String safeKey = concept.trim().replaceAll("[^a-zA-Z0-9_-]", "_");
        return "baton-concepts-" + safeKey + "-" + datePart + ".json";
    }
}
