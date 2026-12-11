package com.tongji.is3.poc.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

@Service
class OidcConfiguration {
    private static final int MAX_DISCOVERY_BYTES = 128 * 1024;
    private static final String SELECT = """
        SELECT enabled,provider_name,issuer_url,client_id,client_secret_enc,client_secret_mask,
            scopes,role_claim_path,default_role,auto_provision
        FROM sso_oidc_config WHERE config_id='default'
        """;
    private static final Timeout TIMEOUT = Timeout.ofSeconds(5);
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AuditEventStore audit;
    private final SecureRandom random = new SecureRandom();
    private final String keyBase64;

    OidcConfiguration(JdbcTemplate jdbc, ObjectMapper json, AuditEventStore audit,
                      @Value("${IS3_OIDC_ENCRYPTION_KEY_BASE64:${is3.session.signing-key-base64:}}") String keyBase64) {
        this.jdbc = jdbc;
        this.json = json;
        this.audit = audit;
        this.keyBase64 = keyBase64;
    }

    View get() {
        return read(false).view();
    }

    @Transactional
    public View save(SessionIdentity actor, Input input) {
        Stored stored = read(true);
        String name = AccessDirectory.required(input.providerName(), 160, "providerName");
        String issuer = AccessDirectory.optional(input.issuerUrl(), 2048, "issuerUrl");
        if (issuer != null) requireHttps(issuer);
        String clientId = AccessDirectory.optional(input.clientId(), 254, "clientId");
        String scopes = AccessDirectory.required(input.scopes(), 512, "scopes");
        if (!Arrays.asList(scopes.split("\\s+")).contains("openid")) throw AccessDirectory.invalid("scopes");
        String claim = AccessDirectory.required(input.roleClaimPath(), 160, "roleClaimPath");
        String defaultRole = AccessDirectory.required(input.defaultRole(), 32, "defaultRole");
        if (!SessionIdentity.HUMAN_ROLES.contains(defaultRole)) throw AccessDirectory.invalid("defaultRole");
        String encrypted = stored.encrypted();
        String mask = stored.view().clientSecretMask();
        if (input.clientSecret() != null && !input.clientSecret().isBlank()) {
            String secret = input.clientSecret();
            if (secret.length() > 4096) throw AccessDirectory.invalid("clientSecret");
            encrypted = encrypt(secret);
            int points = secret.codePointCount(0, secret.length());
            mask = points <= 4 ? "****" : "****" + secret.substring(secret.offsetByCodePoints(0, points - 4));
        }
        if (input.enabled() && (issuer == null || clientId == null || encrypted == null)) {
            throw AccessDirectory.invalid("enabled");
        }
        jdbc.update("""
            UPDATE sso_oidc_config SET enabled=?,provider_name=?,issuer_url=?,client_id=?,client_secret_enc=?,
                client_secret_mask=?,scopes=?,role_claim_path=?,default_role=?,auto_provision=?,updated_at=now(),
                updated_by=? WHERE config_id='default'
            """, input.enabled(), name, issuer, clientId, encrypted, mask, scopes, claim, defaultRole,
            input.autoProvision(), actor.principal());
        audit.append(actor.projectId(), "default", actor.principal(), "updateOidcConfiguration", json.createObjectNode());
        return new View(input.enabled(), name, issuer, clientId, encrypted != null, mask, scopes, claim, defaultRole,
            input.autoProvision());
    }

    Discovery test() {
        String issuer = get().issuerUrl();
        if (issuer == null) throw AccessDirectory.invalid("issuerUrl");
        requireHttps(issuer);
        URI discovery = URI.create(issuer + (issuer.endsWith("/") ? "" : "/") + ".well-known/openid-configuration");
        // 在连接所用的 DNS 解析器中检查目标地址，防止二次解析指向内网。
        var dns = new SystemDefaultDnsResolver() {
            @Override
            public InetAddress[] resolve(String host) throws UnknownHostException {
                InetAddress[] addresses = super.resolve(host);
                if (Arrays.stream(addresses).anyMatch(address -> !publicAddress(address))) {
                    throw new UnknownHostException("OIDC Discovery 目标必须可从公网访问");
                }
                return addresses;
            }
        };
        var manager = PoolingHttpClientConnectionManagerBuilder.create().setDnsResolver(dns).build();
        var config = RequestConfig.custom().setConnectionRequestTimeout(TIMEOUT)
            .setConnectTimeout(TIMEOUT).setResponseTimeout(TIMEOUT).build();
        try (var client = HttpClients.custom().setConnectionManager(manager).setDefaultRequestConfig(config)
            .disableRedirectHandling().disableAutomaticRetries().build()) {
            var request = new HttpGet(discovery);
            request.setHeader("Accept", "application/json");
            return client.execute(request, response -> {
                if (response.getCode() != 200 || response.getEntity() == null) throw unavailable();
                byte[] bytes = response.getEntity().getContent().readNBytes(MAX_DISCOVERY_BYTES + 1);
                if (bytes.length > MAX_DISCOVERY_BYTES) throw unavailable();
                JsonNode body = json.readTree(bytes);
                if (body == null || !Objects.equals(issuer, body.path("issuer").textValue())) throw unavailable();
                String authorization = body.path("authorization_endpoint").textValue();
                String jwks = body.path("jwks_uri").textValue();
                if (https(authorization) == null || https(jwks) == null) throw unavailable();
                return new Discovery(authorization, jwks);
            });
        } catch (IOException failure) {
            throw unavailable();
        }
    }

    static boolean publicAddress(InetAddress address) {
        byte[] bytes = address.getAddress();
        return !address.isAnyLocalAddress() && !address.isLoopbackAddress() && !address.isLinkLocalAddress()
            && !address.isSiteLocalAddress() && !address.isMulticastAddress()
            && (bytes.length == 4
            ? (bytes[0] & 255) != 0 && !((bytes[0] & 255) == 100 && (bytes[1] & 192) == 64)
            : (bytes[0] & 224) == 32);
    }

    private static void requireHttps(String issuer) {
        URI uri = https(issuer);
        if (uri == null || uri.getRawQuery() != null) throw AccessDirectory.invalid("issuerUrl");
        // 直接指定的 IP 可能绕过 HTTP 客户端的 DNS 解析器。
        if (uri.getHost().contains(":") || uri.getHost().matches("[0-9.]+")) {
            throw AccessDirectory.invalid("issuerUrl");
        }
    }

    private static URI https(String value) {
        if (value == null) return null;
        try {
            URI uri = URI.create(value);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                && uri.getUserInfo() == null && uri.getRawFragment() == null ? uri : null;
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    private String encrypt(String secret) {
        try {
            byte[] key = Base64.getDecoder().decode(keyBase64);
            if (key.length < 32) throw unavailable();
            Mac derivation = Mac.getInstance("HmacSHA256");
            derivation.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] derived = derivation.doFinal("is3-oidc-client-secret-v1".getBytes(StandardCharsets.US_ASCII));
            byte[] nonce = new byte[12];
            random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(derived, "AES"), new GCMParameterSpec(128, nonce));
            byte[] ciphertext = cipher.doFinal(secret.getBytes(StandardCharsets.UTF_8));
            return "v1:" + Base64.getEncoder().encodeToString(
                ByteBuffer.allocate(nonce.length + ciphertext.length).put(nonce).put(ciphertext).array());
        } catch (GeneralSecurityException | IllegalArgumentException failure) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "OIDC 客户端密钥加密暂不可用");
        }
    }

    private Stored read(boolean lock) {
        return jdbc.queryForObject(SELECT + (lock ? " FOR UPDATE" : ""), (rs, row) -> {
            String encrypted = rs.getString("client_secret_enc");
            return new Stored(new View(rs.getBoolean("enabled"), rs.getString("provider_name"),
                rs.getString("issuer_url"), rs.getString("client_id"), encrypted != null, rs.getString("client_secret_mask"),
                rs.getString("scopes"), rs.getString("role_claim_path"), rs.getString("default_role"),
                rs.getBoolean("auto_provision")), encrypted);
        });
    }

    private static PlatformException unavailable() {
        return new PlatformException(503, "OIDC_DISCOVERY_FAILED", "无法验证 OIDC Discovery，请检查 Issuer 地址和服务状态");
    }

    record Input(boolean enabled, String providerName, String issuerUrl, String clientId, String clientSecret,
                 String scopes, String roleClaimPath, String defaultRole, boolean autoProvision) {}
    record View(boolean enabled, String providerName, String issuerUrl, String clientId, boolean hasClientSecret,
                String clientSecretMask, String scopes, String roleClaimPath, String defaultRole,
                boolean autoProvision) {}
    record Discovery(String authorizationEndpoint, String jwksUri) {}
    private record Stored(View view, String encrypted) {}
}
