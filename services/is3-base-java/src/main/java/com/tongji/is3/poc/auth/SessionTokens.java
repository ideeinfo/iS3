package com.tongji.is3.poc.auth;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.tongji.is3.poc.common.PlatformException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@Component
public final class SessionTokens {
    static final String ISSUER = "is3-poc-platform";
    static final String AUDIENCE = "is3-platform-api";
    private static final Duration MAX_TTL = Duration.ofMinutes(15);
    private static final int MAX_COMPACT_LENGTH = 8192;
    private final Clock clock;
    private final byte[] signingKey;

    public SessionTokens(@Value("${is3.session.signing-key-base64:}") String key, Clock clock) {
        this.clock = clock;
        signingKey = key.isBlank() ? null : Base64.getDecoder().decode(key);
        if (signingKey != null && signingKey.length < 32) {
            throw new IllegalArgumentException("The session signing key must contain at least 32 bytes");
        }
    }

    // Provisioning is a server-side operation. There is no HTTP token-issuance endpoint.
    public String issue(SessionIdentity identity, Duration ttl) {
        if (signingKey == null) {
            throw new IllegalStateException("The session signing key is not configured");
        }
        if (ttl.compareTo(Duration.ofSeconds(1)) < 0 || ttl.compareTo(MAX_TTL) > 0) {
            throw new IllegalArgumentException("Session lifetime must be between 1 second and 15 minutes");
        }
        Instant issuedAt = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        var claims = new JWTClaimsSet.Builder()
            .issuer(ISSUER)
            .audience(AUDIENCE)
            .subject(identity.principal())
            .issueTime(Date.from(issuedAt))
            .expirationTime(Date.from(issuedAt.plus(ttl)))
            .claim("projectId", identity.projectId())
            .claim("roles", identity.roles().stream().sorted().toList())
            .claim("objectIds", identity.objectIds().stream().sorted().toList())
            .claim("allObjects", identity.allObjects());
        if (identity.gateway() != null) {
            claims.claim("gatewaySite", identity.gateway().siteId()).claim("gatewayId", identity.gateway().gatewayId());
        }
        var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType.JWT).build(), claims.build());
        try {
            token.sign(new MACSigner(signingKey));
            String serialized = token.serialize();
            if (serialized.length() > MAX_COMPACT_LENGTH) {
                throw new IllegalArgumentException("The session scope produces an oversized bearer token");
            }
            return serialized;
        } catch (JOSEException e) {
            throw new IllegalStateException("Unable to sign the session token", e);
        }
    }

    public SessionIdentity authenticate(String authorization) {
        if (signingKey == null || authorization == null || authorization.length() > MAX_COMPACT_LENGTH + 7
            || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw invalidSession();
        }
        try {
            SignedJWT token = SignedJWT.parse(authorization.substring(7));
            if (!JWSAlgorithm.HS256.equals(token.getHeader().getAlgorithm())
                || !JOSEObjectType.JWT.equals(token.getHeader().getType())
                || !token.verify(new MACVerifier(signingKey))) {
                throw invalidSession();
            }
            JWTClaimsSet claims = token.getJWTClaimsSet();
            Instant now = clock.instant();
            Date issued = claims.getIssueTime();
            Date expires = claims.getExpirationTime();
            Date notBefore = claims.getNotBeforeTime();
            List<String> audience = claims.getAudience();
            if (!ISSUER.equals(claims.getIssuer()) || audience == null || !audience.contains(AUDIENCE)
                || issued == null || expires == null || issued.toInstant().isAfter(now)
                || !expires.toInstant().isAfter(now) || expires.toInstant().isAfter(issued.toInstant().plus(MAX_TTL))
                || (notBefore != null && notBefore.toInstant().isAfter(now))) {
                throw invalidSession();
            }
            String project = claims.getStringClaim("projectId");
            String site = claims.getStringClaim("gatewaySite");
            String gateway = claims.getStringClaim("gatewayId");
            var scope = site == null && gateway == null ? null : new SessionIdentity.GatewayScope(site, gateway);
            return new SessionIdentity(project, claims.getSubject(), claimSet(claims, "roles"),
                claimSet(claims, "objectIds"), Boolean.TRUE.equals(claims.getBooleanClaim("allObjects")),
                (project == null ? Set.of() : Set.of(project)), scope);
        } catch (JOSEException | ParseException | IllegalArgumentException e) {
            throw invalidSession();
        }
    }

    private static Set<String> claimSet(JWTClaimsSet claims, String name) throws ParseException {
        List<String> values = claims.getStringListClaim(name);
        if (values != null && values.stream().anyMatch(Objects::isNull)) {
            throw new ParseException("Null entry in the session claim", 0);
        }
        return values == null ? Set.of() : Set.copyOf(values);
    }

    static PlatformException invalidSession() {
        return new PlatformException(401, "UNAUTHENTICATED", "A valid session is required");
    }
}
