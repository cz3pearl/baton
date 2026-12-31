package me.mzj.baton.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.execution.ExecutionPlanService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 链接校验、执行计划与阶段 5/6 执行运行态 REST 接口控制器（计划 3.4、5.9、6.2 & 6.4，路径 {@code /api/executions/*}，见 {@code docs/design/execution-plan-api.md}）。
 * <p>
 * 含 {@code /} 的类型全名一律通过 UTF-8 JSON 请求体传递，绝不放进 URL 路径段。
 */
@RestController
@RequestMapping("/api/executions")
public class ExecutionPlanController {

    private final ExecutionPlanService executionPlanService;

    public ExecutionPlanController(ExecutionPlanService executionPlanService) {
        this.executionPlanService = executionPlanService;
    }

    @PostMapping(value = "/preview", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode preview(@RequestBody(required = false) byte[] rawBody) {
        return executionPlanService.preview(rawBody);
    }

    @PostMapping(value = "/prepare", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode prepare(@RequestBody(required = false) byte[] rawBody) {
        return executionPlanService.prepare(rawBody);
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode listExecutions(
            @RequestParam(name = "status", required = false) String status
    ) {
        return executionPlanService.listExecutions(status);
    }

    @GetMapping(value = "/detail", produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode getExecutionDetail(
            @RequestParam(name = "execution_id", required = false) String executionId
    ) {
        return executionPlanService.getExecutionDetail(executionId);
    }

    @GetMapping(value = "/plan", produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode getExecutionPlan(
            @RequestParam(name = "execution_id", required = false) String executionId
    ) {
        return executionPlanService.getExecutionPlan(executionId);
    }

    @PostMapping(value = "/void", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode voidExecution(@RequestBody(required = false) byte[] rawBody) {
        return executionPlanService.voidExecution(rawBody);
    }

    @PostMapping(value = "/start", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode start(@RequestBody(required = false) byte[] rawBody) {
        return executionPlanService.start(rawBody);
    }

    @PostMapping(value = "/resume", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode resume(@RequestBody(required = false) byte[] rawBody) {
        return executionPlanService.resume(rawBody);
    }

    @PostMapping(value = "/guide-question", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode guideQuestion(@RequestBody(required = false) byte[] rawBody) {
        return executionPlanService.guideQuestion(rawBody);
    }

    @PostMapping(value = "/answer", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode answer(@RequestBody(required = false) byte[] rawBody) {
        return executionPlanService.answer(rawBody);
    }

    @PostMapping(value = "/mark-missing-temp", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode markMissingTemp(@RequestBody(required = false) byte[] rawBody) {
        return executionPlanService.markMissingTemp(rawBody);
    }

    @PostMapping(value = "/confirm-missing-temp", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode confirmMissingTemp(@RequestBody(required = false) byte[] rawBody) {
        return executionPlanService.confirmMissingTemp(rawBody);
    }

    @GetMapping(value = "/runtime", produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode getExecutionRuntime(
            @RequestParam(name = "execution_id", required = false) String executionId
    ) {
        return executionPlanService.getExecutionRuntime(executionId);
    }
}
