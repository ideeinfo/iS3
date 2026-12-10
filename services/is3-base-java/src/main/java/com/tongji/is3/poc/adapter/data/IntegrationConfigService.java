package com.tongji.is3.poc.adapter.data;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.IntegrationConfigItem;
import com.tongji.is3.poc.generated.model.IntegrationConfigList;
import com.tongji.is3.poc.generated.model.IntegrationTestResult;
import com.tongji.is3.poc.generated.model.SaveIntegrationRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Service
public class IntegrationConfigService {
    private static final List<String> PROVIDERS = List.of("cdse", "tianditu", "cloudflare_ai");
    private static final Map<String, String> LABELS = Map.of(
        "cdse", "Copernicus 数据空间（CDSE · Sentinel-2 / DEM）",
        "tianditu", "国家天地图地理信息服务（WMTS 影像底图）",
        "cloudflare_ai", "Cloudflare Workers AI（云端推理服务）"
    );

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final AuditEventStore audit;
    private final RestClient http;

    private final String envCdseClientId;
    private final String envCdseClientSecret;
    private final String envTiandituTk;
    private final String envCfAccountId;
    private final String envCfAiModel;
    private final String envCfApiToken;

    public IntegrationConfigService(
        JdbcClient jdbc,
        ObjectMapper json,
        AuditEventStore audit,
        @Value("${CDSE_CLIENT_ID:}") String envCdseClientId,
        @Value("${CDSE_CLIENT_SECRET:}") String envCdseClientSecret,
        @Value("${TIANDITU_TK:}") String envTiandituTk,
        @Value("${CF_ACCOUNT_ID:}") String envCfAccountId,
        @Value("${CF_AI_MODEL:@cf/meta/llama-3.1-8b-instruct}") String envCfAiModel,
        @Value("${CF_API_TOKEN:}") String envCfApiToken
    ) {
        this.jdbc = jdbc;
        this.json = json;
        this.audit = audit;
        this.envCdseClientId = safeTrim(envCdseClientId);
        this.envCdseClientSecret = safeTrim(envCdseClientSecret);
        this.envTiandituTk = safeTrim(envTiandituTk);
        this.envCfAccountId = safeTrim(envCfAccountId);
        this.envCfAiModel = safeTrim(envCfAiModel).isEmpty() ? "@cf/meta/llama-3.1-8b-instruct" : safeTrim(envCfAiModel);
        this.envCfApiToken = safeTrim(envCfApiToken);

        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(20000);
        this.http = RestClient.builder().requestFactory(factory).build();
    }

    public IntegrationConfigList list(SessionIdentity identity) {
        Map<String, DbRow> rows = loadDbRows();
        List<IntegrationConfigItem> items = PROVIDERS.stream()
            .map(p -> toPublicItem(p, rows.get(p)))
            .toList();
        return new IntegrationConfigList(items);
    }

    public IntegrationConfigItem save(SessionIdentity identity, String provider, SaveIntegrationRequest request) {
        requireAdmin(identity);
        String p = normalizeProvider(provider);
        DbRow existing = loadDbRow(p).orElse(null);

        Map<String, String> mergedConfig = new LinkedHashMap<>(resolveEffectiveConfig(p, existing));
        if (request.config() != null) {
            for (var entry : request.config().entrySet()) {
                String k = entry.getKey() == null ? "" : entry.getKey().strip();
                String v = entry.getValue() == null ? "" : entry.getValue().strip();
                if (!k.isEmpty()) {
                    mergedConfig.put(k, v);
                }
            }
        }
        Map<String, String> cleanConfig = sanitizeConfig(p, mergedConfig);

        String incomingSecret = request.secret() == null ? "" : request.secret().strip();
        String existingSecret = resolveEffectiveSecret(p, existing);
        String finalSecret = incomingSecret.isEmpty() ? existingSecret : incomingSecret;
        Map<String, String> secretMap = finalSecret.isEmpty() ? Map.of() : Map.of("secret", finalSecret);

        boolean enabled = Boolean.TRUE.equals(request.enabled());
        String configJson = writeJson(cleanConfig);
        String secretJson = writeJson(secretMap);

        jdbc.sql("""
            INSERT INTO platform_integration_config (provider, enabled, config_json, secret_json, updated_by, updated_at)
            VALUES (:provider, :enabled, CAST(:configJson AS jsonb), CAST(:secretJson AS jsonb), :updatedBy, now())
            ON CONFLICT (provider) DO UPDATE SET
                enabled = EXCLUDED.enabled,
                config_json = EXCLUDED.config_json,
                secret_json = EXCLUDED.secret_json,
                updated_by = EXCLUDED.updated_by,
                updated_at = now()
            """)
            .param("provider", p)
            .param("enabled", enabled)
            .param("configJson", configJson)
            .param("secretJson", secretJson)
            .param("updatedBy", identity.principal())
            .update();

        audit.append(identity.projectId(), "integration:" + p, identity.principal(),
            "integrations.save", json.createObjectNode()
                .put("provider", p)
                .put("enabled", enabled)
                .put("secretUpdated", !incomingSecret.isEmpty()));

        return toPublicItem(p, loadDbRow(p).orElse(null));
    }

    public IntegrationTestResult test(SessionIdentity identity, String provider) {
        requireAdmin(identity);
        String p = normalizeProvider(provider);
        DbRow row = loadDbRow(p).orElse(null);
        Map<String, String> cfg = resolveEffectiveConfig(p, row);
        String secret = resolveEffectiveSecret(p, row);

        long startNs = System.nanoTime();
        boolean ok = false;
        int statusCode = 0;
        String message;

        try {
            switch (p) {
                case "cdse" -> {
                    String clientId = safeTrim(cfg.get("clientId"));
                    if (clientId.isEmpty() || secret.isEmpty()) {
                        throw new PlatformException(422, "INTEGRATION_UNCONFIGURED", "请先填写 CDSE OAuth Client ID 与 Secret");
                    }
                    var form = new LinkedMultiValueMap<String, String>();
                    form.add("grant_type", "client_credentials");
                    form.add("client_id", clientId);
                    form.add("client_secret", secret);
                    var resp = http.post()
                        .uri("https://identity.dataspace.copernicus.eu/auth/realms/CDSE/protocol/openid-connect/token")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .body(form)
                        .retrieve()
                        .toEntity(String.class);
                    statusCode = resp.getStatusCode().value();
                    JsonNode body = json.readTree(resp.getBody() == null ? "{}" : resp.getBody());
                    ok = statusCode == 200 && body.hasNonNull("access_token");
                    message = ok ? "CDSE OAuth 令牌签发成功，可检索 Sentinel-2 L2A 与 DEM" : "CDSE 未返回有效 access_token";
                }
                case "tianditu" -> {
                    if (secret.isEmpty()) {
                        throw new PlatformException(422, "INTEGRATION_UNCONFIGURED", "请先填写国家天地图 Token (tk)");
                    }
                    String tkEncoded = URLEncoder.encode(secret, StandardCharsets.UTF_8);
                    String tileUrl = "https://t0.tianditu.gov.cn/img_w/wmts?SERVICE=WMTS&REQUEST=GetTile&VERSION=1.0.0"
                        + "&LAYER=img&STYLE=default&TILEMATRIXSET=w&FORMAT=tiles&TILEMATRIX=10&TILEROW=422&TILECOL=853&tk=" + tkEncoded;
                    var resp = http.get()
                        .uri(tileUrl)
                        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                        .header("Referer", "https://is3.ontobase.ai/")
                        .retrieve()
                        .toEntity(byte[].class);
                    statusCode = resp.getStatusCode().value();
                    byte[] bytes = resp.getBody();
                    int len = bytes == null ? 0 : bytes.length;
                    String contentType = resp.getHeaders().getFirst("Content-Type");
                    ok = statusCode == 200 && len > 1000 && (contentType == null || contentType.contains("image"));
                    message = ok
                        ? "天地图 WMTS 影像瓦片探活成功（" + len + " 字节）"
                        : "天地图返回非影像内容（" + statusCode + " / " + contentType + "）";
                }
                case "cloudflare_ai" -> {
                    String accountId = safeTrim(cfg.get("accountId"));
                    if (accountId.isEmpty() || secret.isEmpty()) {
                        throw new PlatformException(422, "INTEGRATION_UNCONFIGURED", "请先填写 Cloudflare Account ID 与 API Token");
                    }
                    String cfUrl = "https://api.cloudflare.com/client/v4/accounts/"
                        + URLEncoder.encode(accountId, StandardCharsets.UTF_8)
                        + "/ai/models/search?per_page=1";
                    var resp = http.get()
                        .uri(cfUrl)
                        .header("Authorization", "Bearer " + secret)
                        .retrieve()
                        .toEntity(String.class);
                    statusCode = resp.getStatusCode().value();
                    JsonNode body = json.readTree(resp.getBody() == null ? "{}" : resp.getBody());
                    ok = statusCode == 200 && body.path("success").asBoolean(false);
                    message = ok
                        ? "Cloudflare Workers AI 凭据有效（默认模型 " + safeTrim(cfg.get("model")) + "）"
                        : "Cloudflare API 返回未成功状态";
                }
                default -> throw new PlatformException(422, "INVALID_PROVIDER", "不支持的外部资源类型：" + p);
            }
        } catch (PlatformException e) {
            throw e;
        } catch (RestClientResponseException err) {
            statusCode = err.getStatusCode().value();
            ok = false;
            message = "远端服务返回 HTTP " + statusCode;
        } catch (Exception err) {
            statusCode = 0;
            ok = false;
            message = "连接失败：" + err.getClass().getSimpleName();
        }

        int latencyMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
        OffsetDateTime testedAt = OffsetDateTime.now(ZoneOffset.UTC);

        jdbc.sql("""
            INSERT INTO platform_integration_config (provider, enabled, config_json, secret_json, last_test_status, last_test_message, last_tested_at, updated_by, updated_at)
            VALUES (:provider, true, '{}'::jsonb, '{}'::jsonb, :status, :msg, now(), :updatedBy, now())
            ON CONFLICT (provider) DO UPDATE SET
                last_test_status = EXCLUDED.last_test_status,
                last_test_message = EXCLUDED.last_test_message,
                last_tested_at = now()
            """)
            .param("provider", p)
            .param("status", ok ? "ok" : "failed")
            .param("msg", message)
            .param("updatedBy", identity.principal())
            .update();

        audit.append(identity.projectId(), "integration:" + p, identity.principal(),
            "integrations.test", json.createObjectNode()
                .put("provider", p)
                .put("ok", ok)
                .put("statusCode", statusCode)
                .put("latencyMs", latencyMs));

        return new IntegrationTestResult(p, ok, statusCode, latencyMs, message, testedAt);
    }

    public CdseCredentials resolveCdseCredentials() {
        DbRow row = loadDbRow("cdse").orElse(null);
        boolean enabled = row == null || row.enabled();
        if (!enabled) {
            return new CdseCredentials("", "", false);
        }
        Map<String, String> cfg = resolveEffectiveConfig("cdse", row);
        String secret = resolveEffectiveSecret("cdse", row);
        return new CdseCredentials(safeTrim(cfg.get("clientId")), secret, true);
    }

    public record CdseCredentials(String clientId, String clientSecret, boolean enabled) {
        public boolean isConfigured() {
            return enabled && !clientId.isEmpty() && !clientSecret.isEmpty();
        }
    }

    private IntegrationConfigItem toPublicItem(String provider, DbRow row) {
        Map<String, String> dbCfg = row == null ? Map.of() : parseMap(row.configJson());
        String dbSecret = row == null ? "" : safeTrim(parseMap(row.secretJson()).get("secret"));
        boolean hasDbValues = !dbCfg.isEmpty() || !dbSecret.isEmpty();

        Map<String, String> effCfg = resolveEffectiveConfig(provider, row);
        String effSecret = resolveEffectiveSecret(provider, row);
        boolean configured = isProviderConfigured(provider, effCfg, effSecret);

        String source;
        if (hasDbValues) {
            source = "database";
        } else if (configured) {
            source = "environment";
        } else {
            source = "unconfigured";
        }

        boolean enabled = row == null || row.enabled();
        return new IntegrationConfigItem(
            IntegrationConfigItem.ProviderEnum.fromValue(provider),
            LABELS.getOrDefault(provider, provider),
            enabled,
            configured,
            IntegrationConfigItem.SourceEnum.fromValue(source),
            effCfg,
            !effSecret.isEmpty(),
            maskSecret(effSecret),
            row == null ? null : row.lastTestStatus(),
            row == null ? null : row.lastTestMessage(),
            row == null ? null : row.lastTestedAt(),
            row == null ? null : row.updatedBy(),
            row == null ? null : row.updatedAt()
        );
    }

    private Map<String, String> resolveEffectiveConfig(String provider, DbRow row) {
        Map<String, String> dbCfg = row == null ? Map.of() : parseMap(row.configJson());
        Map<String, String> out = new LinkedHashMap<>();
        switch (provider) {
            case "cdse" -> out.put("clientId", firstNonBlank(dbCfg.get("clientId"), envCdseClientId));
            case "tianditu" -> {
                // 天地图仅依赖安全密钥 tk
            }
            case "cloudflare_ai" -> {
                out.put("accountId", firstNonBlank(dbCfg.get("accountId"), envCfAccountId));
                out.put("model", firstNonBlank(dbCfg.get("model"), envCfAiModel));
            }
        }
        return out;
    }

    private String resolveEffectiveSecret(String provider, DbRow row) {
        String dbSecret = row == null ? "" : safeTrim(parseMap(row.secretJson()).get("secret"));
        if (!dbSecret.isEmpty()) {
            return dbSecret;
        }
        return switch (provider) {
            case "cdse" -> envCdseClientSecret;
            case "tianditu" -> envTiandituTk;
            case "cloudflare_ai" -> envCfApiToken;
            default -> "";
        };
    }

    private boolean isProviderConfigured(String provider, Map<String, String> cfg, String secret) {
        return switch (provider) {
            case "cdse" -> !safeTrim(cfg.get("clientId")).isEmpty() && !secret.isEmpty();
            case "tianditu" -> !secret.isEmpty();
            case "cloudflare_ai" -> !safeTrim(cfg.get("accountId")).isEmpty() && !secret.isEmpty();
            default -> false;
        };
    }

    private Map<String, String> sanitizeConfig(String provider, Map<String, String> input) {
        Map<String, String> out = new LinkedHashMap<>();
        switch (provider) {
            case "cdse" -> out.put("clientId", safeTrim(input.get("clientId")));
            case "tianditu" -> {
                // no public fields
            }
            case "cloudflare_ai" -> {
                out.put("accountId", safeTrim(input.get("accountId")));
                String model = safeTrim(input.get("model"));
                out.put("model", model.isEmpty() ? "@cf/meta/llama-3.1-8b-instruct" : model);
            }
        }
        return out;
    }

    private Map<String, DbRow> loadDbRows() {
        List<DbRow> list = jdbc.sql("""
            SELECT provider, enabled, config_json::text AS config_json, secret_json::text AS secret_json,
                   last_test_status, last_test_message, last_tested_at, updated_by, updated_at
            FROM platform_integration_config
            """)
            .query((rs, i) -> new DbRow(
                rs.getString("provider"),
                rs.getBoolean("enabled"),
                rs.getString("config_json"),
                rs.getString("secret_json"),
                rs.getString("last_test_status"),
                rs.getString("last_test_message"),
                rs.getObject("last_tested_at", OffsetDateTime.class),
                rs.getString("updated_by"),
                rs.getObject("updated_at", OffsetDateTime.class)
            ))
            .list();
        Map<String, DbRow> map = new LinkedHashMap<>();
        for (DbRow row : list) {
            map.put(row.provider(), row);
        }
        return map;
    }

    private Optional<DbRow> loadDbRow(String provider) {
        return jdbc.sql("""
            SELECT provider, enabled, config_json::text AS config_json, secret_json::text AS secret_json,
                   last_test_status, last_test_message, last_tested_at, updated_by, updated_at
            FROM platform_integration_config
            WHERE provider = :provider
            """)
            .param("provider", provider)
            .query((rs, i) -> new DbRow(
                rs.getString("provider"),
                rs.getBoolean("enabled"),
                rs.getString("config_json"),
                rs.getString("secret_json"),
                rs.getString("last_test_status"),
                rs.getString("last_test_message"),
                rs.getObject("last_tested_at", OffsetDateTime.class),
                rs.getString("updated_by"),
                rs.getObject("updated_at", OffsetDateTime.class)
            ))
            .optional();
    }

    private Map<String, String> parseMap(String raw) {
        if (raw == null || raw.isBlank()) return Map.of();
        try {
            return json.readValue(raw, new TypeReference<Map<String, String>>() {});
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private String writeJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            throw new PlatformException(500, "INTERNAL_ERROR", "配置序列化失败");
        }
    }

    private static String normalizeProvider(String provider) {
        String p = safeTrim(provider);
        if (!PROVIDERS.contains(p)) {
            throw new PlatformException(422, "INVALID_PROVIDER", "不支持的外部资源类型：" + provider);
        }
        return p;
    }

    private static void requireAdmin(SessionIdentity identity) {
        if (!identity.allObjects()) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "仅工程与数据管理员可修改或测试外部资源配置");
        }
    }

    private static String maskSecret(String secret) {
        if (secret == null || secret.isBlank()) return null;
        if (secret.length() <= 4) return "****";
        return "****" + secret.substring(secret.length() - 4);
    }

    private static String firstNonBlank(String a, String b) {
        String sa = safeTrim(a);
        return sa.isEmpty() ? safeTrim(b) : sa;
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.strip();
    }

    private record DbRow(
        String provider,
        boolean enabled,
        String configJson,
        String secretJson,
        String lastTestStatus,
        String lastTestMessage,
        OffsetDateTime lastTestedAt,
        String updatedBy,
        OffsetDateTime updatedAt
    ) {}
}
