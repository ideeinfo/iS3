package com.tongji.is3.poc.auth;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.List;

@RestController
@RequestMapping(CasbinRoleGuard.API_PREFIX)
class AccessControlController {
    private final AccessDirectory directory;
    private final ServiceAccessTokens tokens;
    private final OidcConfiguration oidc;
    private final AccountSessionCookies cookies;

    AccessControlController(AccessDirectory directory, ServiceAccessTokens tokens,
                            OidcConfiguration oidc, AccountSessionCookies cookies) {
        this.directory = directory;
        this.tokens = tokens;
        this.oidc = oidc;
        this.cookies = cookies;
    }

    @GetMapping("/admin/orgs")
    Items<AccessDirectory.Organization> listOrganizations() {
        return new Items<>(directory.organizations());
    }

    @PostMapping("/admin/orgs")
    @ResponseStatus(HttpStatus.CREATED)
    AccessDirectory.Organization createOrganization(@RequestBody AccessDirectory.OrganizationInput input) {
        return directory.createOrganization(input);
    }

    @PutMapping("/admin/orgs/{orgId}")
    AccessDirectory.Organization updateOrganization(@PathVariable String orgId, @RequestBody JsonNode input) {
        return directory.updateOrganization(orgId, input);
    }

    @DeleteMapping("/admin/orgs/{orgId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteOrganization(@PathVariable String orgId) {
        directory.deleteOrganization(orgId);
    }

    @GetMapping("/admin/users")
    Items<AccessDirectory.User> listAccessUsers(@RequestParam(required = false) String orgId,
                                               @RequestParam(required = false) String status,
                                               @RequestParam(required = false) String q) {
        return new Items<>(directory.users(orgId, status, q));
    }

    @PostMapping("/admin/users")
    @ResponseStatus(HttpStatus.CREATED)
    AccessDirectory.User createAccessUser(HttpServletRequest request, @RequestBody AccessDirectory.CreateUser input) {
        return directory.createUser(SessionIdentity.require(request), input);
    }

    @PutMapping("/admin/users/{accountId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void updateAccessUser(HttpServletRequest request, @PathVariable String accountId, @RequestBody JsonNode input) {
        directory.updateUser(SessionIdentity.require(request), accountId, input);
    }

    @PostMapping("/admin/users/{accountId}/status")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void setAccessUserStatus(HttpServletRequest request, @PathVariable String accountId, @RequestBody Status input) {
        directory.updateStatus(SessionIdentity.require(request), accountId, input.status());
    }

    @PostMapping("/admin/users/{accountId}/reset-password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void resetAccessUserPassword(HttpServletRequest request, @PathVariable String accountId, @RequestBody Password input) {
        directory.resetPassword(SessionIdentity.require(request), accountId, input.newPassword());
    }

    @PostMapping("/auth/password")
    ResponseEntity<Void> changeOwnPassword(HttpServletRequest request, @RequestBody Password input) {
        directory.changePassword(SessionIdentity.require(request), input.currentPassword(), input.newPassword());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore())
            .header(HttpHeaders.SET_COOKIE, cookies.cookie(request, "", Duration.ZERO).toString()).build();
    }

    @PutMapping("/project-members/{accountId}/roles")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void updateProjectMemberRoles(HttpServletRequest request, @PathVariable String accountId,
                                  @RequestHeader("X-Project-Id") String projectId, @RequestBody JsonNode input) {
        directory.updateProjectRoles(SessionIdentity.require(request), projectId, accountId, input);
    }

    @GetMapping("/admin/service-tokens")
    Items<ServiceAccessTokens.Token> listServiceAccessTokens() {
        return new Items<>(tokens.list());
    }

    @PostMapping("/admin/service-tokens")
    ResponseEntity<ServiceAccessTokens.Issued> issueServiceAccessToken(HttpServletRequest request,
                                                                       @RequestBody ServiceAccessTokens.Issue input) {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
            .body(tokens.issue(SessionIdentity.require(request), input));
    }

    @PostMapping("/admin/service-tokens/{tokenId}/revoke")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revokeServiceAccessToken(HttpServletRequest request, @PathVariable String tokenId) {
        tokens.revoke(SessionIdentity.require(request), tokenId);
    }

    @GetMapping("/admin/sso/oidc")
    OidcConfiguration.View getOidcConfiguration() {
        return oidc.get();
    }

    @PutMapping("/admin/sso/oidc")
    OidcConfiguration.View updateOidcConfiguration(HttpServletRequest request, @RequestBody OidcConfiguration.Input input) {
        return oidc.save(SessionIdentity.require(request), input);
    }

    @PostMapping("/admin/sso/oidc/test")
    OidcConfiguration.Discovery testOidcDiscovery() {
        return oidc.test();
    }

    record Items<T>(List<T> items) {}
    record Status(String status) {}
    record Password(String currentPassword, String newPassword) {}
}
