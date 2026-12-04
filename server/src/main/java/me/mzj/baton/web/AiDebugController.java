package me.mzj.baton.web;

import java.util.Map;
import me.mzj.baton.ai.AiException;
import me.mzj.baton.ai.AiProvider;
import me.mzj.baton.ai.AiService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/ai")
public class AiDebugController {

    private final AiService aiService;

    public AiDebugController(AiService aiService) {
        this.aiService = aiService;
    }

    public record AiCallRequest(String provider, String model, String prompt) {
    }

    public record AiCallResponse(String provider, String model, String reply) {
    }

    @PostMapping("/call")
    public AiCallResponse call(@RequestBody(required = false) AiCallRequest request) {
        if (request == null || request.prompt() == null || request.prompt().isBlank()) {
            throw new IllegalArgumentException("prompt must not be blank");
        }
        AiProvider provider = (request.provider() != null && !request.provider().isBlank())
                ? AiProvider.fromValue(request.provider())
                : aiService.defaultProvider();
        String effectiveModel = aiService.resolveEffectiveModel(provider, request.model());
        String reply = aiService.call(provider, request.model(), request.prompt());
        return new AiCallResponse(provider.code(), effectiveModel, reply);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> handleBadRequest(IllegalArgumentException ex) {
        return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
    }

    @ExceptionHandler(AiException.class)
    public ResponseEntity<Map<String, String>> handleAiFailure(AiException ex) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("error", ex.getMessage()));
    }
}
