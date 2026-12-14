package me.mzj.baton.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.model.ModelErrorCode;
import me.mzj.baton.typelibrary.TypeLibraryErrorMapper;
import me.mzj.baton.typelibrary.TypeLibraryService;
import me.mzj.baton.typelibrary.TypeLibraryService.ExportDownload;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;

/**
 * 类型库 REST 接口控制器（计划 2.6–2.7，路径 /api/type-library/*，见 docs/design/type-library-api.md）。
 * <p>
 * 类型全名含 {@code /}、设计名称为任意文字，一律不放进 URL 路径段：查询与导出用查询参数，写操作与预演用 UTF-8 JSON 请求体。
 */
@RestController
@RequestMapping("/api/type-library")
public class TypeLibraryController {

    private static final MediaType APPLICATION_JSON_UTF8 =
            new MediaType("application", "json", StandardCharsets.UTF_8);
    private static final MediaType TEXT_PLAIN_UTF8 =
            new MediaType("text", "plain", StandardCharsets.UTF_8);

    private final TypeLibraryService typeLibraryService;

    public TypeLibraryController(TypeLibraryService typeLibraryService) {
        this.typeLibraryService = typeLibraryService;
    }

    // ==================== 只读查询与导出 ====================

    @GetMapping(value = "/types", produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode listTypes() {
        return typeLibraryService.listTypes();
    }

    @GetMapping(value = "/types/detail", produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode getTypeDetail(
            @RequestParam(name = "name", required = false) String name,
            @RequestParam(name = "view", required = false) String view
    ) {
        return typeLibraryService.getTypeDetail(name, view);
    }

    @GetMapping(value = "/lookup", produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode lookup(
            @RequestParam(name = "name", required = false) String name,
            @RequestParam(name = "design", required = false) String design
    ) {
        return typeLibraryService.lookup(name, design);
    }

    @GetMapping(value = "/versions", produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode listVersions(
            @RequestParam(name = "identifier", required = false) String identifier
    ) {
        return typeLibraryService.listVersions(identifier);
    }

    @GetMapping(value = "/designs", produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode listDesigns(
            @RequestParam(name = "status", required = false) String status
    ) {
        return typeLibraryService.listDesigns(status);
    }

    @GetMapping(value = "/designs/detail", produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode getDesignDetail(
            @RequestParam(name = "name", required = false) String name
    ) {
        return typeLibraryService.getDesignDetail(name);
    }

    @GetMapping("/designs/export")
    public ResponseEntity<?> exportDesign(
            @RequestParam(name = "name", required = false) String name,
            @RequestParam(name = "include_references", required = false) String includeReferences
    ) {
        boolean withReferences = parseIncludeReferences(includeReferences);
        if (withReferences) {
            return ResponseEntity.ok()
                    .contentType(APPLICATION_JSON_UTF8)
                    .body(typeLibraryService.exportDesignWithReferences(name));
        }
        ExportDownload dl = typeLibraryService.exportDesignDownload(name);
        String filename = buildExportFilename(dl.designName());
        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(filename, StandardCharsets.UTF_8)
                .build();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .contentType(APPLICATION_JSON_UTF8)
                .body(dl.packageJson().getBytes(StandardCharsets.UTF_8));
    }

    @GetMapping("/designs/ai-pack")
    public ResponseEntity<byte[]> exportAiPack(
            @RequestParam(name = "name", required = false) String name
    ) {
        String pack = typeLibraryService.exportAiPack(name);
        return ResponseEntity.ok()
                .contentType(TEXT_PLAIN_UTF8)
                .body(pack.getBytes(StandardCharsets.UTF_8));
    }

    // ==================== 设计、版本与导入操作 ====================

    @PostMapping(value = "/designs", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode createDesign(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.createDesign(rawBody);
    }

    @PostMapping(value = "/designs/abandon", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode abandonDesign(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.abandonDesign(rawBody);
    }

    @PostMapping(value = "/designs/finalize", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode finalizeDesign(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.finalizeDesign(rawBody);
    }

    @PostMapping(value = "/designs/preview", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode previewDesign(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.previewDesign(rawBody);
    }

    @PostMapping(value = "/designs/import/preview", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode previewImport(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.previewImport(rawBody);
    }

    @PostMapping(value = "/designs/import", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode confirmImport(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.confirmImport(rawBody);
    }

    @PostMapping(value = "/drafts", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode createDraft(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.createDraft(rawBody);
    }

    @PostMapping(value = "/drafts/verify", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode verifyDraft(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.verifyDraft(rawBody);
    }

    @PutMapping(value = "/drafts", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode saveDraft(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.saveDraft(rawBody);
    }

    @PostMapping(value = "/drafts/delete", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode deleteDraft(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.deleteDraft(rawBody);
    }

    @PostMapping(value = "/versions/deprecate", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode deprecateVersion(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.deprecateVersion(rawBody);
    }

    @PostMapping(value = "/versions/delete", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode deleteVersion(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.deleteVersion(rawBody);
    }

    private static boolean parseIncludeReferences(String raw) {
        if (raw == null || raw.isEmpty() || "false".equals(raw)) {
            return false;
        }
        if ("true".equals(raw)) {
            return true;
        }
        throw TypeLibraryErrorMapper.modelError(
                ModelErrorCode.FORMAT_VALUE_INVALID,
                "include_references 参数只允许为 true 或 false: " + raw
        );
    }

    private static String buildExportFilename(String designName) {
        String safe = designName.trim().replaceAll("[/\\\\:*?\"<>|\\p{Cntrl}]", "_");
        if (safe.isEmpty()) {
            safe = "design";
        }
        return "baton-design-" + safe + ".json";
    }
}
