package me.mzj.baton.web;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import me.mzj.baton.ai.AiException;
import me.mzj.baton.execution.ExecutionPlanApiException;
import me.mzj.baton.progress.ProgressMilestoneNotFoundException;
import me.mzj.baton.progress.ProgressSourceInvalidException;
import me.mzj.baton.progress.ProgressStepNotFoundException;
import me.mzj.baton.typelibrary.TypeLibraryApiException;
import me.mzj.baton.workbench.CaseRepositoryException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingPathVariableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class GlobalApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalApiExceptionHandler.class);

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleBadRequest(
            IllegalArgumentException ex,
            HttpServletRequest request) {
        log.warn("Bad request on {} {}: {}", request.getMethod(), request.getRequestURI(), ex.getMessage());
        return buildErrorResponse(HttpStatus.BAD_REQUEST, ex.getMessage(), request);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadableBody(
            HttpMessageNotReadableException ex,
            HttpServletRequest request) {
        log.warn("Invalid JSON payload on {} {}: {}", request.getMethod(), request.getRequestURI(), ex.getMessage());
        return buildErrorResponse(HttpStatus.BAD_REQUEST, "请求体 JSON 格式不合法", request);
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Map<String, Object>> handleMissingParam(
            MissingServletRequestParameterException ex,
            HttpServletRequest request) {
        String message = "缺少必填请求参数: " + ex.getParameterName();
        log.warn("Missing request param on {} {}: {}", request.getMethod(), request.getRequestURI(), message);
        return buildErrorResponse(HttpStatus.BAD_REQUEST, message, request);
    }

    @ExceptionHandler(MissingPathVariableException.class)
    public ResponseEntity<Map<String, Object>> handleMissingPathVariable(
            MissingPathVariableException ex,
            HttpServletRequest request) {
        String message = "缺少路径参数: " + ex.getVariableName();
        log.warn("Missing path variable on {} {}: {}", request.getMethod(), request.getRequestURI(), message);
        return buildErrorResponse(HttpStatus.BAD_REQUEST, message, request);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> handleTypeMismatch(
            MethodArgumentTypeMismatchException ex,
            HttpServletRequest request) {
        String message = "请求参数类型不合法: " + ex.getName();
        log.warn("Argument type mismatch on {} {}: param={} value={} detail={}",
                request.getMethod(), request.getRequestURI(), ex.getName(), ex.getValue(), ex.getMessage());
        return buildErrorResponse(HttpStatus.BAD_REQUEST, message, request);
    }

    @ExceptionHandler(ServletRequestBindingException.class)
    public ResponseEntity<Map<String, Object>> handleRequestBinding(
            ServletRequestBindingException ex,
            HttpServletRequest request) {
        log.warn("Request binding failed on {} {}: {}", request.getMethod(), request.getRequestURI(), ex.getMessage());
        return buildErrorResponse(HttpStatus.BAD_REQUEST, "请求参数绑定失败: " + ex.getMessage(), request);
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Map<String, Object>> handleNotFound(
            NoSuchElementException ex,
            HttpServletRequest request) {
        log.warn("Resource not found on {} {}: {}", request.getMethod(), request.getRequestURI(), ex.getMessage());
        return buildErrorResponse(HttpStatus.NOT_FOUND, ex.getMessage(), request);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> handleUnmappedEndpoint(
            NoResourceFoundException ex,
            HttpServletRequest request) {
        String uri = request.getRequestURI();
        log.warn("Unmapped endpoint or static resource: {} {}", request.getMethod(), uri);
        return buildErrorResponse(HttpStatus.NOT_FOUND, "Not Found: " + uri, request);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethodNotAllowed(
            HttpRequestMethodNotSupportedException ex,
            HttpServletRequest request) {
        String message = "不支持的 HTTP 方法: " + ex.getMethod();
        log.warn("Method not allowed on {} {}: supported={}",
                request.getMethod(), request.getRequestURI(), ex.getSupportedHttpMethods());
        return buildErrorResponse(HttpStatus.METHOD_NOT_ALLOWED, message, request);
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<Map<String, Object>> handleNotAcceptable(
            HttpMediaTypeNotAcceptableException ex,
            HttpServletRequest request) {
        log.warn("Media type not acceptable on {} {}: {}", request.getMethod(), request.getRequestURI(), ex.getMessage());
        return buildErrorResponse(HttpStatus.NOT_ACCEPTABLE, "不支持的响应媒体类型", request);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleUnsupportedMediaType(
            HttpMediaTypeNotSupportedException ex,
            HttpServletRequest request) {
        String message = "不支持的请求媒体类型: " + ex.getContentType();
        log.warn("Unsupported media type on {} {}: {}", request.getMethod(), request.getRequestURI(), message);
        return buildErrorResponse(HttpStatus.UNSUPPORTED_MEDIA_TYPE, message, request);
    }

    @ExceptionHandler(ErrorResponseException.class)
    public ResponseEntity<Map<String, Object>> handleErrorResponseException(
            ErrorResponseException ex,
            HttpServletRequest request) {
        HttpStatusCode status = ex.getStatusCode();
        String message = (ex.getBody().getDetail() != null && !ex.getBody().getDetail().isBlank())
                ? ex.getBody().getDetail()
                : ex.getMessage();
        if (status.is5xxServerError()) {
            log.error("Server error response on {} {}: status={} detail={}",
                    request.getMethod(), request.getRequestURI(), status.value(), message, ex);
        } else {
            log.warn("Client error response on {} {}: status={} detail={}",
                    request.getMethod(), request.getRequestURI(), status.value(), message);
        }
        return buildErrorResponse(status, message, request);
    }

    @ExceptionHandler(TypeLibraryApiException.class)
    public ResponseEntity<Map<String, Object>> handleTypeLibraryApiError(
            TypeLibraryApiException ex,
            HttpServletRequest request) {
        log.warn("Type library business error on {} {}: status={} code={} message={}",
                request.getMethod(), request.getRequestURI(), ex.status().value(), ex.errorCode(), ex.getMessage());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", ex.errorCode());
        body.put("message", ex.getMessage());
        return ResponseEntity.status(ex.status()).body(body);
    }

    @ExceptionHandler(ExecutionPlanApiException.class)
    public ResponseEntity<Map<String, Object>> handleExecutionPlanApiError(
            ExecutionPlanApiException ex,
            HttpServletRequest request) {
        log.warn("Execution plan business error on {} {}: status={} code={} message={}",
                request.getMethod(), request.getRequestURI(), ex.status().value(), ex.errorCode(), ex.getMessage());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", ex.errorCode());
        body.put("message", ex.getMessage());
        return ResponseEntity.status(ex.status()).body(body);
    }

    @ExceptionHandler(ProgressSourceInvalidException.class)
    public ResponseEntity<Map<String, Object>> handleProgressSourceInvalid(
            ProgressSourceInvalidException ex,
            HttpServletRequest request) {
        log.warn("Progress source verification failed on {} {}: issueCount={} message={}",
                request.getMethod(), request.getRequestURI(), ex.issues().size(), ex.getMessage());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", ProgressSourceInvalidException.ERROR_CODE);
        body.put("message", ex.getMessage());
        body.put("issues", ex.issues());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body);
    }

    @ExceptionHandler(ProgressStepNotFoundException.class)
    public ResponseEntity<Map<String, Object>> handleProgressStepNotFound(
            ProgressStepNotFoundException ex,
            HttpServletRequest request) {
        log.warn("Progress step not found on {} {}: step={}",
                request.getMethod(), request.getRequestURI(), ex.stepId());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", ProgressStepNotFoundException.ERROR_CODE);
        body.put("message", ex.getMessage());
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body);
    }

    @ExceptionHandler(ProgressMilestoneNotFoundException.class)
    public ResponseEntity<Map<String, Object>> handleProgressMilestoneNotFound(
            ProgressMilestoneNotFoundException ex,
            HttpServletRequest request) {
        log.warn("Progress milestone stage not found on {} {}: stageKey={}",
                request.getMethod(), request.getRequestURI(), ex.stageKey());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", ProgressMilestoneNotFoundException.ERROR_CODE);
        body.put("message", ex.getMessage());
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body);
    }

    @ExceptionHandler(CaseRepositoryException.class)
    public ResponseEntity<Map<String, Object>> handleCaseRepositoryFailure(
            CaseRepositoryException ex,
            HttpServletRequest request) {
        log.error("Workbench case repository failure on {} {}: {}",
                request.getMethod(), request.getRequestURI(), ex.getMessage());
        return buildErrorResponse(HttpStatus.INTERNAL_SERVER_ERROR, ex.getMessage(), request);
    }

    @ExceptionHandler(AiException.class)
    public ResponseEntity<Map<String, Object>> handleAiFailure(
            AiException ex,
            HttpServletRequest request) {
        log.error("AI invocation failed on {} {}: {}", request.getMethod(), request.getRequestURI(), ex.getMessage(), ex);
        return buildErrorResponse(HttpStatus.BAD_GATEWAY, ex.getMessage(), request);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnexpected(
            Exception ex,
            HttpServletRequest request) {
        log.error("Unhandled exception on {} {}", request.getMethod(), request.getRequestURI(), ex);
        return buildErrorResponse(HttpStatus.INTERNAL_SERVER_ERROR, "服务器内部错误: " + ex.getMessage(), request);
    }

    static ResponseEntity<Map<String, Object>> buildErrorResponse(
            HttpStatusCode status,
            String message,
            HttpServletRequest request) {
        String resolvedMessage = (message != null && !message.isBlank()) ? message : status.toString();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", resolvedMessage);
        body.put("status", status.value());
        body.put("path", request.getRequestURI());
        String requestId = resolveRequestId(request);
        if (requestId != null && !requestId.isBlank()) {
            body.put("requestId", requestId);
        }
        return ResponseEntity.status(status).body(body);
    }

    private static String resolveRequestId(HttpServletRequest request) {
        String mdcId = MDC.get(ApiRequestLoggingFilter.MDC_REQUEST_ID_KEY);
        if (mdcId != null && !mdcId.isBlank()) {
            return mdcId;
        }
        Object attr = request.getAttribute(ApiRequestLoggingFilter.REQUEST_ID_ATTR);
        return attr instanceof String s ? s : null;
    }
}
