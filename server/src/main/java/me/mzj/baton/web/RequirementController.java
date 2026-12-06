package me.mzj.baton.web;

import java.util.List;
import me.mzj.baton.requirement.RequirementEntity;
import me.mzj.baton.requirement.RequirementService;
import me.mzj.baton.requirement.RequirementService.CreateRequirementCommand;
import me.mzj.baton.requirement.RequirementService.RequirementPage;
import me.mzj.baton.requirement.RequirementService.UpdateRequirementCommand;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/requirements")
public class RequirementController {

    public static final String HEADER_TOTAL_COUNT = "X-Total-Count";
    public static final String HEADER_PAGE_LIMIT = "X-Page-Limit";
    public static final String HEADER_PAGE_OFFSET = "X-Page-Offset";

    private final RequirementService requirementService;

    public RequirementController(RequirementService requirementService) {
        this.requirementService = requirementService;
    }

    @GetMapping
    public ResponseEntity<List<RequirementEntity>> listRequirements(
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "keyword", required = false) String keyword,
            @RequestParam(name = "limit", required = false) Integer limit,
            @RequestParam(name = "offset", required = false) Integer offset) {
        RequirementPage page = requirementService.listRequirements(status, keyword, limit, offset);
        return ResponseEntity.ok()
                .header(HEADER_TOTAL_COUNT, String.valueOf(page.total()))
                .header(HEADER_PAGE_LIMIT, String.valueOf(page.limit()))
                .header(HEADER_PAGE_OFFSET, String.valueOf(page.offset()))
                .body(page.items());
    }

    @GetMapping("/{id}")
    public RequirementEntity getRequirement(@PathVariable Long id) {
        return requirementService.getById(id);
    }

    @GetMapping("/by-code/{reqCode}")
    public RequirementEntity getByReqCode(@PathVariable String reqCode) {
        return requirementService.getByReqCode(reqCode);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public RequirementEntity createRequirement(@RequestBody(required = false) CreateRequirementCommand request) {
        return requirementService.createRequirement(request);
    }

    @PutMapping("/{id}")
    public RequirementEntity updateRequirement(
            @PathVariable Long id,
            @RequestBody(required = false) UpdateRequirementCommand request) {
        return requirementService.updateRequirement(id, request);
    }

    @PutMapping("/by-code/{reqCode}")
    public RequirementEntity updateByReqCode(
            @PathVariable String reqCode,
            @RequestBody(required = false) UpdateRequirementCommand request) {
        return requirementService.updateByReqCode(reqCode, request);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteRequirement(@PathVariable Long id) {
        requirementService.deleteRequirement(id);
    }
}
