package com.tongji.is3.poc.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
@Order(-100)
final class CanonicalApiFilter extends OncePerRequestFilter {
    static final String API_PREFIX = "/api/v1";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        String prefix = request.getContextPath() + API_PREFIX;
        String original = request.getRequestURI();
        if (!original.startsWith(prefix + "/")) {
            chain.doFilter(request, response);
            return;
        }
        String resolved = request.getContextPath() + legacyPath(original.substring(request.getContextPath().length()));
        // 同一请求进入同一组端点、授权规则和幂等记录。
        chain.doFilter(new HttpServletRequestWrapper(request) {
            @Override
            public String getRequestURI() {
                return resolved;
            }

            @Override
            public String getServletPath() {
                String path = super.getServletPath();
                return path.startsWith(API_PREFIX + "/") ? legacyPath(path) : path;
            }

            @Override
            public StringBuffer getRequestURL() {
                StringBuffer url = super.getRequestURL();
                return url.replace(url.length() - original.length(), url.length(), resolved);
            }
        }, response);
    }

    private static String legacyPath(String path) {
        return CasbinRoleGuard.API_PREFIX + path.substring(API_PREFIX.length());
    }
}
