package com.tongji.is3.poc.auth;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;

@RestController
@RequestMapping(path = CasbinRoleGuard.API_PREFIX + "/auth", produces = MediaType.APPLICATION_JSON_VALUE)
public class AccountAuthController {
    private final AccountSessions sessions;
    private final AccountSessionCookies cookies;
    private final CasbinRoleGuard roles;

    AccountAuthController(AccountSessions sessions, AccountSessionCookies cookies, CasbinRoleGuard roles) {
        this.sessions = sessions;
        this.cookies = cookies;
        this.roles = roles;
    }

    @PostMapping(path = "/login", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AccountSessions.AuthSession> authLogin(HttpServletRequest request,
                                                                 @RequestBody AccountSessions.LoginRequest body) {
        cookies.requireSameOriginForWrite(request);
        var session = sessions.login(body, cookies.token(request));
        var cookie = cookies.cookie(request, session.token(), session.remaining());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .header(HttpHeaders.SET_COOKIE, cookie.toString()).body(withCapabilities(request, session.account()));
    }

    @GetMapping("/me")
    public ResponseEntity<?> getAuthSession(HttpServletRequest request) {
        var account = sessions.session(cookies.token(request));
        if (account.isPresent()) {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(withCapabilities(request, account.get()));
        }
        var hints = sessions.hints();
        var error = new LinkedHashMap<String, Object>();
        error.put("code", "UNAUTHENTICATED");
        error.put("message", "A valid session is required");
        error.put("fields", List.of());
        error.put("retryable", false);
        if (!hints.testAccounts().isEmpty() || hints.ssoEnabled()) {
            error.put("details", hints);
        }
        return ResponseEntity.status(401).cacheControl(CacheControl.noStore()).body(error);
    }

    private AccountSessions.AuthSession withCapabilities(HttpServletRequest request, AccountSessions.AuthSession account) {
        return account.withIotCapabilities(
            roles.hasAllowedRole(account.rolesFor(true), "listDeviceChannels"),
            InternalClientNetwork.isInternal(request) && roles.hasAllowedRole(account.rolesFor(false), "replayTelemetry"));
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> authLogout(HttpServletRequest request) {
        cookies.requireSameOriginForWrite(request);
        sessions.logout(cookies.token(request));
        var expired = cookies.cookie(request, "", Duration.ZERO);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore())
            .header(HttpHeaders.SET_COOKIE, expired.toString()).build();
    }
}
