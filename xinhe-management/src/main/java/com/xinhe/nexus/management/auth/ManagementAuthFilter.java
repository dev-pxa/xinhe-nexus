package com.xinhe.nexus.management.auth;

import com.xinhe.nexus.common.api.ApiResponse;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class ManagementAuthFilter extends OncePerRequestFilter {
    private static final java.util.Set<String> FEISHU_LOGIN_PATHS = java.util.Set.of(
            "/api/auth/feishu/native/start", "/api/auth/feishu/native/complete", "/api/auth/feishu/start", "/api/auth/feishu/callback", "/api/auth/feishu/session",
            "/api/auth/feishu/verify", "/api/auth/feishu/bind");
    private final ManagementAuthService authService;
    private final ObjectMapper objectMapper;

    public ManagementAuthFilter(ManagementAuthService authService, ObjectMapper objectMapper) {
        this.authService = authService;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return !path.startsWith("/api/")
                || path.equals("/api/auth/login")
                || path.equals("/api/auth/login/company")
                || FEISHU_LOGIN_PATHS.contains(path)
                || path.equals("/api/auth/logout")
                || path.equals("/api/system/bootstrap")
                || path.startsWith("/api/public/onboarding/forms/")
                || path.startsWith("/actuator/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        ManagementUser currentUser = authService.currentUser(request);
        if (currentUser == null) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setCharacterEncoding("UTF-8");
            response.setContentType(MediaType.APPLICATION_JSON_VALUE + ";charset=UTF-8");
            objectMapper.writeValue(response.getWriter(), ApiResponse.failure(401, "未登录或登录已过期"));
            return;
        }
        String accountContext = request.getHeader("X-Xinhe-Account");
        String activeContext = ManagementAuthService.accountContext(currentUser);
        String path = request.getRequestURI();
        boolean assistantMutation = (path.startsWith("/api/ai/") || path.startsWith("/api/platform/ai/"))
                && !"/api/ai/mcp".equals(path)
                && ("POST".equals(request.getMethod()) || "PUT".equals(request.getMethod()));
        if ((assistantMutation || accountContext != null) && !activeContext.equals(accountContext)) {
            response.setStatus(HttpServletResponse.SC_CONFLICT);
            response.setCharacterEncoding("UTF-8");
            response.setContentType(MediaType.APPLICATION_JSON_VALUE + ";charset=UTF-8");
            objectMapper.writeValue(response.getWriter(), ApiResponse.failure(409, "登录账号已切换，请刷新页面后继续"));
            return;
        }
        request.setAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE, currentUser);
        chain.doFilter(request, response);
    }
}
