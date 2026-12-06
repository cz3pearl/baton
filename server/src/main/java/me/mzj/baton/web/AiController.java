package me.mzj.baton.web;

import java.util.List;
import me.mzj.baton.ai.AiConfigManagementService;
import me.mzj.baton.ai.AiConfigManagementService.InstanceUpsertCommand;
import me.mzj.baton.ai.AiConfigManagementService.ProviderUpsertCommand;
import me.mzj.baton.ai.AiProvider;
import me.mzj.baton.ai.AiService;
import me.mzj.baton.ai.AiService.AiCallLogPage;
import me.mzj.baton.ai.AiService.AiCallResult;
import me.mzj.baton.ai.model.AiCallLogEntity;
import me.mzj.baton.ai.model.AiCallLogSummaryView;
import me.mzj.baton.ai.model.ModelInstanceView;
import me.mzj.baton.ai.model.ProviderConfigView;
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
@RequestMapping("/api/ai")
public class AiController {

    private final AiConfigManagementService managementService;
    private final AiService aiService;

    public AiController(AiConfigManagementService managementService, AiService aiService) {
        this.managementService = managementService;
        this.aiService = aiService;
    }

    public record AiCallRequest(String instanceKey, String provider, String model, String prompt) {
    }

    public record AiCallResponse(String instanceKey, String provider, String model, long durationMs, String reply) {
        static AiCallResponse fromResult(AiCallResult result) {
            return new AiCallResponse(
                    result.instanceKey(),
                    result.provider().code(),
                    result.model(),
                    result.durationMs(),
                    result.reply()
            );
        }
    }

    @GetMapping("/providers")
    public List<ProviderConfigView> listProviders() {
        return managementService.listProviders();
    }

    @PostMapping("/providers")
    @ResponseStatus(HttpStatus.CREATED)
    public ProviderConfigView createProvider(@RequestBody ProviderUpsertCommand request) {
        return managementService.createProvider(request);
    }

    @PutMapping("/providers/{id}")
    public ProviderConfigView updateProvider(@PathVariable Long id, @RequestBody ProviderUpsertCommand request) {
        return managementService.updateProvider(id, request);
    }

    @DeleteMapping("/providers/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteProvider(@PathVariable Long id) {
        managementService.deleteProvider(id);
    }

    @GetMapping("/instances")
    public List<ModelInstanceView> listInstances(
            @RequestParam(name = "onlyAvailable", defaultValue = "false") boolean onlyAvailable) {
        return managementService.listInstances(onlyAvailable);
    }

    @PostMapping("/instances")
    @ResponseStatus(HttpStatus.CREATED)
    public ModelInstanceView createInstance(@RequestBody InstanceUpsertCommand request) {
        return managementService.createInstance(request);
    }

    @PutMapping("/instances/{id}")
    public ModelInstanceView updateInstance(@PathVariable Long id, @RequestBody InstanceUpsertCommand request) {
        return managementService.updateInstance(id, request);
    }

    @PostMapping("/instances/{id}/default")
    public ModelInstanceView setDefaultInstance(@PathVariable Long id) {
        return managementService.setDefaultInstance(id);
    }

    @DeleteMapping("/instances/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteInstance(@PathVariable Long id) {
        managementService.deleteInstance(id);
    }

    @PostMapping("/call")
    public AiCallResponse call(@RequestBody(required = false) AiCallRequest request) {
        if (request == null || request.prompt() == null || request.prompt().isBlank()) {
            throw new IllegalArgumentException("prompt must not be blank");
        }
        AiCallResult result;
        if (request.instanceKey() != null && !request.instanceKey().isBlank()) {
            result = aiService.callInstanceWithMetadata(request.instanceKey(), request.prompt());
        } else if (request.provider() != null && !request.provider().isBlank()) {
            AiProvider provider = AiProvider.fromValue(request.provider());
            result = aiService.callProviderWithMetadata(provider, request.model(), request.prompt());
        } else {
            result = aiService.callDefaultWithMetadata(request.prompt());
        }
        return AiCallResponse.fromResult(result);
    }

    @GetMapping("/call-logs")
    public ResponseEntity<List<AiCallLogSummaryView>> listCallLogs(
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "instanceKey", required = false) String instanceKey,
            @RequestParam(name = "limit", required = false) Integer limit,
            @RequestParam(name = "offset", required = false) Integer offset) {
        AiCallLogPage page = aiService.listCallLogs(status, instanceKey, limit, offset);
        return ResponseEntity.ok()
                .header(RequirementController.HEADER_TOTAL_COUNT, String.valueOf(page.total()))
                .header(RequirementController.HEADER_PAGE_LIMIT, String.valueOf(page.limit()))
                .header(RequirementController.HEADER_PAGE_OFFSET, String.valueOf(page.offset()))
                .body(page.items());
    }

    @GetMapping("/call-logs/{id}")
    public AiCallLogEntity getCallLog(@PathVariable Long id) {
        return aiService.getCallLog(id);
    }
}
