package com.tongji.is3.poc.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration(proxyBeanMethods = false)
public class PlatformAuthMvcConfiguration implements WebMvcConfigurer {
    private final SessionTokens tokens;
    private final CasbinRoleGuard roles;
    private final AccountSessions sessions;
    private final AccountSessionCookies cookies;
    private final ServiceAccessTokens serviceTokens;

    public PlatformAuthMvcConfiguration(SessionTokens tokens, CasbinRoleGuard roles) {
        this(tokens, roles, (AccountSessions) null, null, null);
    }

    @Autowired
    PlatformAuthMvcConfiguration(SessionTokens tokens, CasbinRoleGuard roles,
                                 ObjectProvider<AccountSessions> sessions,
                                 ObjectProvider<AccountSessionCookies> cookies,
                                 ObjectProvider<ServiceAccessTokens> serviceTokens) {
        this(tokens, roles, sessions.getIfAvailable(), cookies.getIfAvailable(), serviceTokens.getIfAvailable());
    }

    private PlatformAuthMvcConfiguration(SessionTokens tokens, CasbinRoleGuard roles,
                                         AccountSessions sessions, AccountSessionCookies cookies, ServiceAccessTokens serviceTokens) {
        this.tokens = tokens;
        this.roles = roles;
        this.sessions = sessions;
        this.cookies = cookies;
        this.serviceTokens = serviceTokens;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new SessionInterceptor(tokens, roles, sessions, cookies, serviceTokens))
            .addPathPatterns(CasbinRoleGuard.API_PREFIX, CasbinRoleGuard.API_PREFIX + "/**")
            .order(Ordered.HIGHEST_PRECEDENCE);
    }

    static final class SessionInterceptor implements HandlerInterceptor {
        private final SessionTokens tokens;
        private final CasbinRoleGuard roles;
        private final AccountSessions sessions;
        private final AccountSessionCookies cookies;
        private final ServiceAccessTokens serviceTokens;

        SessionInterceptor(SessionTokens tokens, CasbinRoleGuard roles, AccountSessions sessions,
                           AccountSessionCookies cookies, ServiceAccessTokens serviceTokens) {
            this.tokens = tokens;
            this.roles = roles;
            this.sessions = sessions;
            this.cookies = cookies;
            this.serviceTokens = serviceTokens;
        }

        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
            if (!(handler instanceof HandlerMethod method) || method.getBeanType() == AccountAuthController.class) {
                return true;
            }
            roles.requireNetwork(method.getMethod().getName(), request);
            var credentials = request.getHeaders(HttpHeaders.AUTHORIZATION);
            SessionIdentity identity;
            if (credentials.hasMoreElements()) {
                String header = credentials.nextElement();
                if (credentials.hasMoreElements()) throw SessionTokens.invalidSession();
                identity = serviceTokens != null && ServiceAccessTokens.accepts(header)
                    ? serviceTokens.authenticate(header, request.getHeader("X-Project-Id"))
                    : tokens.authenticate(header);
            } else if (sessions != null && cookies != null) {
                cookies.requireSameOriginForWrite(request);
                boolean readOnly = "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod());
                identity = sessions.identity(cookies.token(request), readOnly,
                    request.getHeader(AccountSessions.CONTEXT_HEADER));
            } else {
                throw SessionTokens.invalidSession();
            }
            String mapping = (String) request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            String httpMethod = "HEAD".equals(request.getMethod()) ? "GET" : request.getMethod();
            String operationId = method.getMethod().getName();
            roles.requireHttpAllowed(identity, operationId, httpMethod, mapping);
            String projectHeader = request.getHeader("X-Project-Id");
            if (projectHeader != null && java.util.Set.of("createRegistryObject", "updateRegistryObject",
                "archiveRegistryObject", "restoreRegistryObject").contains(operationId)) identity.requireProject(projectHeader);
            request.setAttribute(SessionIdentity.REQUEST_ATTRIBUTE, identity);
            return true;
        }
    }
}
