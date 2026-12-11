package me.mzj.baton.web;

import me.mzj.baton.workbench.WorkbenchDtos.CasesPageResponse;
import me.mzj.baton.workbench.WorkbenchDtos.RunNodeRequest;
import me.mzj.baton.workbench.WorkbenchDtos.RunNodeResponse;
import me.mzj.baton.workbench.WorkbenchDtos.RunSingleCaseResponse;
import me.mzj.baton.workbench.WorkbenchDtos.TreeResponse;
import me.mzj.baton.workbench.WorkbenchDtos.TryRequest;
import me.mzj.baton.workbench.WorkbenchDtos.TryResponse;
import me.mzj.baton.workbench.WorkbenchService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 验证台 REST 接口控制器（路径 /api/workbench/*，沿用 /api 统一鉴权）。
 */
@RestController
@RequestMapping("/api/workbench")
public class WorkbenchController {

    private final WorkbenchService workbenchService;

    public WorkbenchController(WorkbenchService workbenchService) {
        this.workbenchService = workbenchService;
    }

    @GetMapping("/tree")
    public TreeResponse getTree() {
        return workbenchService.getTree();
    }

    @GetMapping("/cases")
    public CasesPageResponse listCases(
            @RequestParam(name = "nodeId", defaultValue = "root") String nodeId,
            @RequestParam(name = "status", defaultValue = "ALL") String status,
            @RequestParam(name = "offset", defaultValue = "0") int offset,
            @RequestParam(name = "limit", defaultValue = "25") int limit
    ) {
        return workbenchService.listCases(nodeId, status, offset, limit);
    }

    @PostMapping("/try")
    public TryResponse tryCapability(@RequestBody(required = false) TryRequest request) {
        return workbenchService.tryCapability(request);
    }

    @PostMapping("/cases/{caseId}/run")
    public RunSingleCaseResponse runSingleCase(@PathVariable("caseId") String caseId) {
        return workbenchService.runSingleCase(caseId);
    }

    @PostMapping("/run")
    public RunNodeResponse runNode(@RequestBody(required = false) RunNodeRequest request) {
        String nodeId = request == null ? null : request.nodeId();
        return workbenchService.runNode(nodeId);
    }
}
