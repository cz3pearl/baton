package me.mzj.baton.web;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import me.mzj.baton.concept.io.ConceptExportService;
import org.slf4j.MDC;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/concept-io")
public class ConceptIoController {

    public static final String READ_ONLY_ERROR_CODE = "LEGACY_CONCEPT_READ_ONLY";
    public static final String READ_ONLY_ERROR_MESSAGE = "旧概念模块已改为只读，新定义请在“概念定义”中进行";

    private static final MediaType APPLICATION_JSON_UTF8 =
            new MediaType("application", "json", StandardCharsets.UTF_8);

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
    public ResponseEntity<Map<String, Object>> exportAiPack(HttpServletRequest request) {
        return rejectReadOnly(request);
    }

    @PostMapping("/import/preview")
    public ResponseEntity<Map<String, Object>> previewImport(HttpServletRequest request) {
        return rejectReadOnly(request);
    }

    @PostMapping("/import")
    public ResponseEntity<Map<String, Object>> confirmImport(HttpServletRequest request) {
        return rejectReadOnly(request);
    }

    private static ResponseEntity<Map<String, Object>> rejectReadOnly(HttpServletRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", READ_ONLY_ERROR_CODE);
        body.put("error", READ_ONLY_ERROR_MESSAGE);
        body.put("status", HttpStatus.GONE.value());
        body.put("path", request.getRequestURI());
        String requestId = resolveRequestId(request);
        if (requestId != null && !requestId.isBlank()) {
            body.put("requestId", requestId);
        }
        return ResponseEntity.status(HttpStatus.GONE)
                .contentType(APPLICATION_JSON_UTF8)
                .body(body);
    }

    private static String resolveRequestId(HttpServletRequest request) {
        String mdcId = MDC.get(ApiRequestLoggingFilter.MDC_REQUEST_ID_KEY);
        if (mdcId != null && !mdcId.isBlank()) {
            return mdcId;
        }
        Object attr = request.getAttribute(ApiRequestLoggingFilter.REQUEST_ID_ATTR);
        return attr instanceof String s ? s : null;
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
