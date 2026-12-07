package me.mzj.baton.web;

import java.util.List;
import me.mzj.baton.concept.ConceptQueryService;
import me.mzj.baton.concept.ConceptQueryService.ConceptSummaryView;
import me.mzj.baton.concept.ConceptQueryService.ConceptTreeView;
import me.mzj.baton.concept.ConceptQueryService.ConceptVersionDetailView;
import me.mzj.baton.concept.ConceptQueryService.ConceptVersionSummaryView;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/concepts")
public class ConceptController {

    private final ConceptQueryService conceptQueryService;

    public ConceptController(ConceptQueryService conceptQueryService) {
        this.conceptQueryService = conceptQueryService;
    }

    @GetMapping
    public List<ConceptSummaryView> listConcepts() {
        return conceptQueryService.listConcepts();
    }

    @GetMapping("/{conceptKey}/versions")
    public List<ConceptVersionSummaryView> listVersions(@PathVariable String conceptKey) {
        return conceptQueryService.listVersions(conceptKey);
    }

    @GetMapping("/{conceptKey}/versions/{versionNo}")
    public ConceptVersionDetailView getVersionDetail(
            @PathVariable String conceptKey,
            @PathVariable int versionNo) {
        return conceptQueryService.getVersionDetail(conceptKey, versionNo);
    }

    @GetMapping("/{conceptKey}/versions/{versionNo}/tree")
    public ConceptTreeView getVersionTree(
            @PathVariable String conceptKey,
            @PathVariable int versionNo) {
        return conceptQueryService.getVersionTree(conceptKey, versionNo);
    }
}
