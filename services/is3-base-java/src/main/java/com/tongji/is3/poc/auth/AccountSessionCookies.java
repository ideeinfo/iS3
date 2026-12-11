package com.tongji.is3.poc.auth;

import com.tongji.is3.poc.common.PlatformException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Duration;
import java.util.Set;

@Component
final class AccountSessionCookies {
    static final String NAME = "IS3_SESSION";
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    private final boolean secureCookie;

    AccountSessionCookies(@Value("${is3.mode:local}") String mode,
                          @Value("${IS3_AUTH_COOKIE_SECURE:false}") boolean secureCookie) {
        this.secureCookie = secureCookie || !Set.of("local", "test", "sandbox").contains(mode);
    }

    String[] headers(HttpServletRequest request, String token, Duration maxAge) {
        return new String[]{
            cookie(request, token, maxAge, CasbinRoleGuard.API_PREFIX).toString(),
            cookie(request, token, maxAge, CanonicalApiFilter.API_PREFIX).toString()
        };
    }

    private ResponseCookie cookie(HttpServletRequest request, String token, Duration maxAge, String path) {
        return ResponseCookie.from(NAME, token).httpOnly(true).secure(request.isSecure() || secureCookie)
            .sameSite("Lax").path(path).maxAge(maxAge).build();
    }

    String token(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        String found = null;
        for (Cookie cookie : cookies) {
            if (NAME.equals(cookie.getName())) {
                if (found != null) {
                    return null;
                }
                found = cookie.getValue();
            }
        }
        return found;
    }

    void requireSameOriginForWrite(HttpServletRequest request) {
        if (SAFE_METHODS.contains(request.getMethod())) {
            return;
        }
        String fetchSite = request.getHeader("Sec-Fetch-Site");
        String origin = request.getHeader(HttpHeaders.ORIGIN);
        if (("cross-site".equals(fetchSite) || "same-site".equals(fetchSite))
            || (origin != null && !matchesOrigin(request, origin))) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "This operation requires a same-origin request");
        }
    }

    private boolean matchesOrigin(HttpServletRequest request, String origin) {
        try {
            var source = URI.create(origin);
            String scheme = request.isSecure() || secureCookie ? "https" : request.getScheme();
            String host = request.getHeader(HttpHeaders.HOST);
            if (host == null) {
                host = request.getServerName() + ":" + request.getServerPort();
            }
            var destination = URI.create(scheme + "://" + host);
            return scheme.equals(source.getScheme()) && source.getHost() != null
                && source.getHost().equalsIgnoreCase(destination.getHost()) && port(source) == port(destination)
                && source.getUserInfo() == null && source.getRawPath().isEmpty()
                && source.getQuery() == null && source.getFragment() == null;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private static int port(URI uri) {
        return uri.getPort() == -1 ? ("https".equals(uri.getScheme()) ? 443 : 80) : uri.getPort();
    }
}
