package me.mzj.baton.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.typelibrary.TypeLibraryService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 类型库 REST 接口控制器（计划 2.6，路径 /api/type-library/*，见 docs/design/type-library-api.md）。
 * <p>
 * 类型全名含 {@code /}、设计名称为任意文字，一律不放进 URL 路径段：查询用查询参数，写操作与预演用 UTF-8 JSON 请求体。
 */
@RestController
@RequestMapping(value = "/api/type-library", produces = MediaType.APPLICATION_JSON_VALUE)
public class TypeLibraryController {

    private final TypeLibraryService typeLibraryService;

    public TypeLibraryController(TypeLibraryService typeLibraryService) {
        this.typeLibraryService = typeLibraryService;
    }

    // ==================== 只读查询 ====================

    @GetMapping("/lookup")
    public ObjectNode lookup(
            @RequestParam(name = "name", required = false) String name,
            @RequestParam(name = "design", required = false) String design
    ) {
        return typeLibraryService.lookup(name, design);
    }

    @GetMapping("/versions")
    public ObjectNode listVersions(
            @RequestParam(name = "identifier", required = false) String identifier
    ) {
        return typeLibraryService.listVersions(identifier);
    }

    @GetMapping("/designs")
    public ObjectNode listDesigns(
            @RequestParam(name = "status", required = false) String status
    ) {
        return typeLibraryService.listDesigns(status);
    }

    @GetMapping("/designs/detail")
    public ObjectNode getDesignDetail(
            @RequestParam(name = "name", required = false) String name
    ) {
        return typeLibraryService.getDesignDetail(name);
    }

    // ==================== 设计与版本操作 ====================

    @PostMapping(value = "/designs", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode createDesign(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.createDesign(rawBody);
    }

    @PostMapping(value = "/designs/abandon", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode abandonDesign(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.abandonDesign(rawBody);
    }

    @PostMapping(value = "/designs/finalize", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode finalizeDesign(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.finalizeDesign(rawBody);
    }

    @PostMapping(value = "/designs/preview", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode previewDesign(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.previewDesign(rawBody);
    }

    @PostMapping(value = "/drafts", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode createDraft(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.createDraft(rawBody);
    }

    @PutMapping(value = "/drafts", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode saveDraft(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.saveDraft(rawBody);
    }

    @PostMapping(value = "/drafts/delete", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode deleteDraft(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.deleteDraft(rawBody);
    }

    @PostMapping(value = "/versions/deprecate", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode deprecateVersion(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.deprecateVersion(rawBody);
    }

    @PostMapping(value = "/versions/delete", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode deleteVersion(@RequestBody(required = false) byte[] rawBody) {
        return typeLibraryService.deleteVersion(rawBody);
    }
}
