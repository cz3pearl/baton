package me.mzj.baton.web;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import me.mzj.baton.requirement.RequirementEntity;
import me.mzj.baton.requirement.RequirementService;
import me.mzj.baton.requirement.RequirementService.CreateRequirementCommand;
import me.mzj.baton.requirement.RequirementService.UpdateRequirementCommand;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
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

    private final RequirementService requirementService;

    public RequirementController(RequirementService requirementService) {
        this.requirementService = requirementService;
    }

    @GetMapping
    public List<RequirementEntity> listRequirements(
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "keyword", required = false) String keyword) {
        return requirementService.listRequirements(status, keyword);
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

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> handleBadRequest(IllegalArgumentException ex) {
        return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Map<String, String>> handleNotFound(NoSuchElementException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", ex.getMessage()));
    }
}
