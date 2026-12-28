package com.chainline.config;

import com.chainline.audit.AuditContext;
import com.chainline.audit.AuditService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(2)
public class ApiKeyFilter extends OncePerRequestFilter {
    private final ApiAccess apiAccess;
    private final ChainlineProperties properties;
    private final AuditService audit;

    public ApiKeyFilter(ApiAccess apiAccess, ChainlineProperties properties, AuditService audit) {
        this.apiAccess = apiAccess;
        this.properties = properties;
        this.audit = audit;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        long length = request.getContentLengthLong();
        if (length > properties.getMaxPayloadBytes()) {
            write(response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, "PAYLOAD_TOO_LARGE", "Request body exceeded size limit");
            return;
        }

        String path = request.getRequestURI();
        boolean management = path.startsWith("/api/") && !path.startsWith("/api/hooks/");
        try {
            if (management && apiAccess.enabled()) {
                String provided = bearer(request.getHeader("Authorization"));
                if (provided == null) {
                    provided = request.getHeader("X-Chainline-Key");
                }
                if (!apiAccess.matches(provided)) {
                    AuditContext.set("anonymous");
                    audit.record("api.auth.fail", "api", path, null, Map.of("method", request.getMethod()));
                    write(response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHENTICATED", "API authentication failed");
                    return;
                }
                AuditContext.set("api");
            } else if (path.startsWith("/api/hooks/")) {
                AuditContext.set("webhook");
            } else if (management) {
                AuditContext.set("local");
            }
            filterChain.doFilter(request, response);
        } finally {
            AuditContext.clear();
        }
    }

    private String bearer(String authorization) {
        if (authorization == null) {
            return null;
        }
        if (authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return authorization.substring(7).trim();
        }
        return null;
    }

    private void write(HttpServletResponse response, int status, String code, String error) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write("{\"error\":\"" + error + "\",\"code\":\"" + code + "\",\"retryable\":false}");
    }
}
