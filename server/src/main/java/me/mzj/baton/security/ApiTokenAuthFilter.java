package me.mzj.baton.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import me.mzj.baton.web.ApiRequestLoggingFilter;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class ApiTokenAuthFilter extends OncePerRequestFilter {

    public static final String BATON_TOKEN_HEADER = "X-Baton-Token";
    private static final String BEARER_PREFIX = "Bearer ";

    private final BatonSecurityProperties securityProperties;
    private final ObjectMapper objectMapper;

    public ApiTokenAuthFilter(BatonSecurityProperties securityProperties, ObjectMapper objectMapper) {
        this.securityProperties = securityProperties;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null || !uri.startsWith("/api/")) {
            return true;
        }
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        return "/api/health".equals(uri);
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String configuredToken = securityProperties.getApiToken() != null
                ? securityProperties.getApiToken().trim()
                : "";
        if (configuredToken.isEmpty()) {
            filterChain.doFilter(request, response);
            return;
        }

        String candidateToken = extractToken(request);
        if (candidateToken != null && constantTimeEquals(configuredToken, candidateToken)) {
            filterChain.doFilter(request, response);
            return;
        }

        writeUnauthorizedResponse(request, response);
    }

    private static String extractToken(HttpServletRequest request) {
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authHeader != null) {
            String trimmed = authHeader.trim();
            if (trimmed.length() > BEARER_PREFIX.length()
                    && trimmed.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
                String token = trimmed.substring(BEARER_PREFIX.length()).trim();
                if (!token.isEmpty()) {
                    return token;
                }
            }
        }
        String customHeader = request.getHeader(BATON_TOKEN_HEADER);
        if (customHeader != null && !customHeader.isBlank()) {
            return customHeader.trim();
        }
        return null;
    }

    private static boolean constantTimeEquals(String expected, String actual) {
        byte[] expectedBytes = expected.getBytes(StandardCharsets.UTF_8);
        byte[] actualBytes = actual.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expectedBytes, actualBytes);
    }

    private void writeUnauthorizedResponse(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setStatus(HttpStatus.UNAUTHORIZED.value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"baton\"");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.UNAUTHORIZED.value());
        body.put("error", "Unauthorized: valid API token required");
        body.put("path", request.getRequestURI());
        String requestId = MDC.get(ApiRequestLoggingFilter.MDC_REQUEST_ID_KEY);
        if (requestId == null || requestId.isBlank()) {
            Object attr = request.getAttribute(ApiRequestLoggingFilter.REQUEST_ID_ATTR);
            if (attr != null) {
                requestId = attr.toString();
            }
        }
        if (requestId != null && !requestId.isBlank()) {
            body.put("requestId", requestId);
        }
        response.getWriter().write(objectMapper.writeValueAsString(body));
    }
}
