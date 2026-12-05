package me.mzj.baton.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingRequestWrapper;
import org.springframework.web.util.ContentCachingResponseWrapper;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ApiRequestLoggingFilter extends OncePerRequestFilter {

    public static final String REQUEST_ID_HEADER = "X-Request-Id";
    public static final String MDC_REQUEST_ID_KEY = "requestId";
    public static final String REQUEST_ID_ATTR = ApiRequestLoggingFilter.class.getName() + ".requestId";

    private static final int MAX_CACHE_BYTES = 64 * 1024;
    private static final Logger log = LoggerFactory.getLogger(ApiRequestLoggingFilter.class);

    private final LogPayloadSanitizer sanitizer;

    public ApiRequestLoggingFilter(LogPayloadSanitizer sanitizer) {
        this.sanitizer = sanitizer;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri == null || !uri.startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String requestId = sanitizer.resolveOrGenerateRequestId(request.getHeader(REQUEST_ID_HEADER));
        MDC.put(MDC_REQUEST_ID_KEY, requestId);
        request.setAttribute(REQUEST_ID_ATTR, requestId);

        ContentCachingRequestWrapper requestWrapper = (request instanceof ContentCachingRequestWrapper existing)
                ? existing
                : new ContentCachingRequestWrapper(request, MAX_CACHE_BYTES);
        ContentCachingResponseWrapper responseWrapper = (response instanceof ContentCachingResponseWrapper existing)
                ? existing
                : new ContentCachingResponseWrapper(response);

        responseWrapper.setHeader(REQUEST_ID_HEADER, requestId);

        long startNs = System.nanoTime();
        String method = requestWrapper.getMethod();
        String uri = requestWrapper.getRequestURI();
        String sanitizedQuery = sanitizer.sanitizeQueryString(requestWrapper.getQueryString());
        String fullPath = sanitizedQuery.isEmpty() ? uri : uri + "?" + sanitizedQuery;
        String clientIp = requestWrapper.getRemoteAddr();
        Throwable uncaught = null;

        try {
            filterChain.doFilter(requestWrapper, responseWrapper);
        } catch (Throwable ex) {
            uncaught = ex;
            throw ex;
        } finally {
            try {
                long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
                String reqBody = sanitizer.sanitizeBody(
                        requestWrapper.getContentAsByteArray(),
                        requestWrapper.getContentType(),
                        resolveCharset(requestWrapper.getCharacterEncoding()),
                        LogPayloadSanitizer.DEFAULT_MAX_BODY_CHARS
                );
                String respBody = sanitizer.sanitizeBody(
                        responseWrapper.getContentAsByteArray(),
                        responseWrapper.getContentType(),
                        resolveCharset(responseWrapper.getCharacterEncoding()),
                        LogPayloadSanitizer.DEFAULT_MAX_BODY_CHARS
                );

                if (uncaught != null) {
                    log.error(
                            "HTTP {} {} -> UNHANDLED_EXCEPTION ({} ms) ip={} reqBody={} respBody={}",
                            method, fullPath, durationMs, clientIp, reqBody, respBody, uncaught
                    );
                } else {
                    int status = responseWrapper.getStatus();
                    if (status >= 500) {
                        log.error(
                                "HTTP {} {} -> {} ({} ms) ip={} reqBody={} respBody={}",
                                method, fullPath, status, durationMs, clientIp, reqBody, respBody
                        );
                    } else if (status >= 400) {
                        log.warn(
                                "HTTP {} {} -> {} ({} ms) ip={} reqBody={} respBody={}",
                                method, fullPath, status, durationMs, clientIp, reqBody, respBody
                        );
                    } else {
                        log.info(
                                "HTTP {} {} -> {} ({} ms) ip={} reqBody={} respBody={}",
                                method, fullPath, status, durationMs, clientIp, reqBody, respBody
                        );
                    }
                }
            } finally {
                responseWrapper.copyBodyToResponse();
                MDC.remove(MDC_REQUEST_ID_KEY);
            }
        }
    }

    private static Charset resolveCharset(String encoding) {
        if (encoding == null || encoding.isBlank()) {
            return StandardCharsets.UTF_8;
        }
        try {
            return Charset.forName(encoding);
        } catch (Exception ignored) {
            return StandardCharsets.UTF_8;
        }
    }
}
