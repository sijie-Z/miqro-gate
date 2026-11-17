package com.miqroera.miqrokey.controlplane.security;

import com.miqroera.miqrokey.domain.model.UserRole;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.UUID;

/**
 * Interceptor that enforces {@link RequireRole} annotations on controller
 * methods and denies-by-default all {@code /api/v1/admin/**} paths to
 * non-SYSTEM_ADMIN users. Returns 401/403 with RFC 9457
 * {@code application/problem+json} responses.
 *
 * <p>
 * Ordering matters: the {@code /api/v1/admin/**} path rule is checked first and
 * returns before the annotation branch, so {@link RequireRole} is <b>never
 * effective on admin paths</b> (#1292) — annotating an admin controller is
 * silently ignored. The annotation branch only runs for non-admin paths (where
 * it is currently unused repository-wide). Do not add {@code @RequireRole} to
 * admin endpoints expecting it to widen or narrow access; change the path rule
 * instead.
 * </p>
 */
@Component
public class RoleInterceptor implements HandlerInterceptor {

    private static final Logger LOG = LoggerFactory.getLogger(RoleInterceptor.class);

    private final UserContext userContext;

    public RoleInterceptor(UserContext userContext) {
        this.userContext = userContext;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        // #723: decide on the same normalized path the handler matcher routed on —
        // the raw URI keeps semicolon content and would skip this gate.
        String path = RequestPaths.lookupPath(request);

        // Deny-by-default: all /api/v1/admin/** require SYSTEM_ADMIN
        if (path.startsWith("/api/v1/admin/")) {
            if (!userContext.isAuthenticated()) {
                sendProblem(response, 401, "UNAUTHORIZED", "Authentication required", resolveRequestId(request));
                return false;
            }
            if (userContext.getUser().role() != UserRole.SYSTEM_ADMIN) {
                sendProblem(response, 403, "FORBIDDEN", "该操作需要系统管理员（SYSTEM_ADMIN）权限。", resolveRequestId(request));
                return false;
            }
            return true;
        }

        if (!(handler instanceof HandlerMethod method)) {
            return true;
        }

        RequireRole classAnnotation = method.getBeanType().getAnnotation(RequireRole.class);
        RequireRole methodAnnotation = method.getMethodAnnotation(RequireRole.class);
        UserRole required = null;
        if (methodAnnotation != null) {
            required = methodAnnotation.value();
        } else if (classAnnotation != null) {
            required = classAnnotation.value();
        }

        if (required == null) {
            return true;
        }

        if (!userContext.isAuthenticated()) {
            sendProblem(response, 401, "UNAUTHORIZED", "Authentication required", resolveRequestId(request));
            return false;
        }

        // SYSTEM_ADMIN can access everything (admin override)
        if (userContext.getUser().role() == UserRole.SYSTEM_ADMIN) {
            return true;
        }

        // Exact role match for non-admin users
        if (userContext.getUser().role() != required) {
            sendProblem(response, 403, "FORBIDDEN", "Insufficient permissions", resolveRequestId(request));
            return false;
        }

        return true;
    }

    private void sendProblem(HttpServletResponse response, int status, String code, String title, String requestId) {
        try {
            response.setStatus(status);
            response.setContentType("application/problem+json");
            // #630: without an explicit charset the servlet writer defaults to
            // ISO-8859-1 and Chinese titles turn into '?' — the problem+json
            // main path (GlobalExceptionHandler) already sets UTF-8; this raw
            // writer is the only bypass.
            response.setCharacterEncoding(java.nio.charset.StandardCharsets.UTF_8.name());
            response.getWriter().write(ProblemJson.of(status, title, code, null, requestId));
        } catch (Exception e) {
            LOG.error("Failed to write role problem response", e);
        }
    }

    private static String resolveRequestId(HttpServletRequest request) {
        String header = request.getHeader("X-Request-Id");
        return (header != null && !header.isBlank()) ? header : UUID.randomUUID().toString();
    }
}
