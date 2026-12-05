package me.mzj.baton.web;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.web.servlet.error.ErrorController;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ApiErrorController implements ErrorController {

    private static final Logger log = LoggerFactory.getLogger(ApiErrorController.class);

    private final LogPayloadSanitizer sanitizer;

    public ApiErrorController(LogPayloadSanitizer sanitizer) {
        this.sanitizer = sanitizer;
    }

    @RequestMapping("${server.error.path:${error.path:/error}}")
    public ResponseEntity<Map<String, Object>> handleError(
            HttpServletRequest request,
            HttpServletResponse response) {
        HttpStatus status = resolveStatus(request);
        String originalUri = resolveOriginalUri(request);
        String errorMessage = resolveMessage(request, status);
        Throwable exception = resolveException(request);

        String existingRequestId = resolveExistingRequestId(request);
        boolean addedMdc = false;
        String requestId = existingRequestId;
        if (requestId == null || requestId.isBlank()) {
            requestId = sanitizer.resolveOrGenerateRequestId(request.getHeader(ApiRequestLoggingFilter.REQUEST_ID_HEADER));
            MDC.put(ApiRequestLoggingFilter.MDC_REQUEST_ID_KEY, requestId);
            addedMdc = true;
        }

        try {
            response.setHeader(ApiRequestLoggingFilter.REQUEST_ID_HEADER, requestId);

            if (status.is5xxServerError()) {
                if (exception != null) {
                    log.error(
                            "Fallback /error dispatch: {} {} -> {} ip={} message={}",
                            request.getMethod(), originalUri, status.value(), request.getRemoteAddr(), errorMessage, exception
                    );
                } else {
                    log.error(
                            "Fallback /error dispatch: {} {} -> {} ip={} message={}",
                            request.getMethod(), originalUri, status.value(), request.getRemoteAddr(), errorMessage
                    );
                }
            } else {
                log.warn(
                        "Fallback /error dispatch: {} {} -> {} ip={} message={}",
                        request.getMethod(), originalUri, status.value(), request.getRemoteAddr(), errorMessage
                );
            }

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", errorMessage);
            body.put("status", status.value());
            body.put("path", originalUri);
            body.put("requestId", requestId);
            return ResponseEntity.status(status).body(body);
        } finally {
            if (addedMdc) {
                MDC.remove(ApiRequestLoggingFilter.MDC_REQUEST_ID_KEY);
            }
        }
    }

    private static HttpStatus resolveStatus(HttpServletRequest request) {
        Object statusAttr = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        if (statusAttr instanceof Integer code) {
            HttpStatus resolved = HttpStatus.resolve(code);
            if (resolved != null) {
                return resolved;
            }
        }
        return HttpStatus.INTERNAL_SERVER_ERROR;
    }

    private static String resolveOriginalUri(HttpServletRequest request) {
        Object uriAttr = request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI);
        if (uriAttr instanceof String s && !s.isBlank()) {
            return s;
        }
        return request.getRequestURI();
    }

    private static Throwable resolveException(HttpServletRequest request) {
        Object exAttr = request.getAttribute(RequestDispatcher.ERROR_EXCEPTION);
        return exAttr instanceof Throwable t ? t : null;
    }

    private static String resolveMessage(HttpServletRequest request, HttpStatus status) {
        Object msgAttr = request.getAttribute(RequestDispatcher.ERROR_MESSAGE);
        if (msgAttr instanceof String s && !s.isBlank()) {
            return s;
        }
        Throwable ex = resolveException(request);
        if (ex != null && ex.getMessage() != null && !ex.getMessage().isBlank()) {
            return ex.getMessage();
        }
        return status.getReasonPhrase();
    }

    private static String resolveExistingRequestId(HttpServletRequest request) {
        String mdcId = MDC.get(ApiRequestLoggingFilter.MDC_REQUEST_ID_KEY);
        if (mdcId != null && !mdcId.isBlank()) {
            return mdcId;
        }
        Object attr = request.getAttribute(ApiRequestLoggingFilter.REQUEST_ID_ATTR);
        return attr instanceof String s ? s : null;
    }
}
