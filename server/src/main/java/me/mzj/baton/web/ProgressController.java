package me.mzj.baton.web;

import me.mzj.baton.progress.ProgressDtos;
import me.mzj.baton.progress.ProgressService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Objects;

/**
 * 构建进度只读 HTTP 接口控制器（零数据库依赖）。
 */
@RestController
@RequestMapping("/api/progress")
public class ProgressController {

    private final ProgressService progressService;

    public ProgressController(ProgressService progressService) {
        this.progressService = Objects.requireNonNull(progressService, "progressService");
    }

    @GetMapping
    public ProgressDtos.ProgressOverviewResponse getOverview() {
        return progressService.getOverview();
    }

    @GetMapping("/steps/{stepId}")
    public ProgressDtos.StepDetailResponse getStepDetail(@PathVariable("stepId") String stepId) {
        return progressService.getStepDetail(stepId);
    }

    @GetMapping("/milestones/{stageKey}")
    public ProgressDtos.MilestoneDetailResponse getMilestoneDetail(@PathVariable("stageKey") String stageKey) {
        return progressService.getMilestoneDetail(stageKey);
    }

    @GetMapping("/capabilities")
    public ProgressDtos.CapabilitiesIndexResponse getCapabilities() {
        return progressService.getCapabilitiesIndex();
    }
}
