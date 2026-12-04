package com.tongji.is3.poc.common;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import org.erdtman.jcs.JsonCanonicalizer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.function.Supplier;

@Component
public final class IdempotencyAspect {
    private static final JsonFactory STRICT_JSON = JsonFactory.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .build();

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ObjectReader responseReader;
    private final TransactionTemplate transaction;

    public IdempotencyAspect(JdbcTemplate jdbc, ObjectMapper json, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.json = json;
        this.responseReader = json.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .without(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES);
        this.transaction = new TransactionTemplate(transactions);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** Runs an already authorized command using its original UTF-8 request body. */
    public Outcome execute(CommandKey key, byte[] jsonBody, Supplier<Outcome> action) {
        String bodyHash = canonicalBodySha256(jsonBody);
        return Objects.requireNonNull(transaction.execute(ignored -> apply(key, bodyHash, action)));
    }

    private Outcome apply(CommandKey key, String bodyHash, Supplier<Outcome> action) {
        // A concurrent request waits for the first transaction to commit or roll back here.
        int claimed = jdbc.update("""
            INSERT INTO command_log (project_id, principal, operation, idem_key, target_path, body_sha, state)
            VALUES (?, ?, ?, ?, ?, ?, 'pending')
            ON CONFLICT (project_id, principal, operation, idem_key) DO NOTHING
            """, key.projectId(), key.principal(), key.operation(), key.idempotencyKey(), key.targetPath(), bodyHash);
        if (claimed == 0) {
            return replay(key, bodyHash);
        }

        Outcome result = Objects.requireNonNull(action.get(), "Missing command outcome");
        jdbc.update("""
            UPDATE command_log
            SET state = 'done', resource_ref = ?, response_status = ?, response_json = ?
            WHERE project_id = ? AND principal = ? AND operation = ? AND idem_key = ?
            """, result.resourceRef(), result.status(), encode(result.body()),
            key.projectId(), key.principal(), key.operation(), key.idempotencyKey());
        return result;
    }

    private Outcome replay(CommandKey key, String bodyHash) {
        StoredCommand previous = jdbc.queryForObject("""
            SELECT target_path, body_sha, state, resource_ref, response_status, response_json
            FROM command_log
            WHERE project_id = ? AND principal = ? AND operation = ? AND idem_key = ?
            """, (row, index) -> new StoredCommand(row.getString("target_path"), row.getString("body_sha"),
            row.getString("state"), row.getString("resource_ref"), row.getObject("response_status", Integer.class),
            row.getString("response_json")), key.projectId(), key.principal(), key.operation(), key.idempotencyKey());
        if (previous == null || !key.targetPath().equals(previous.targetPath()) || !bodyHash.equals(previous.bodyHash())) {
            throw new PlatformException(409, "IDEMPOTENCY_CONFLICT", "同一幂等键已用于其他请求内容或目标");
        }
        if (!"done".equals(previous.state()) || previous.responseStatus() == null) {
            throw new PlatformException(409, "IDEMPOTENCY_CONFLICT", "该幂等键的原始响应不可重放");
        }
        return new Outcome(previous.responseStatus(), decode(previous.responseJson()), previous.resourceRef());
    }

    public static String canonicalBodySha256(byte[] body) {
        if (body == null) {
            throw new PlatformException(400, "INVALID_REQUEST", "幂等写请求须包含有效的 UTF-8 JSON");
        }
        try {
            String input = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            validateJson(input);
            // The JCS library requires an object or an array at the root. An array wrapper also accepts scalar JSON.
            String wrapped = new JsonCanonicalizer("[" + input + "]").getEncodedString();
            byte[] canonical = wrapped.substring(1, wrapped.length() - 1).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (IOException exception) {
            throw new PlatformException(400, "INVALID_REQUEST", "幂等写请求须包含有效的 UTF-8 JSON");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Missing SHA-256", exception);
        }
    }

    private static void validateJson(String input) throws IOException {
        try (JsonParser parser = STRICT_JSON.createParser(input)) {
            int depth = 0;
            boolean finished = false;
            for (JsonToken token = parser.nextToken(); token != null; token = parser.nextToken()) {
                if (finished) {
                    throw new IOException("Trailing JSON token");
                }
                if (token.isStructStart()) {
                    depth++;
                } else if (token.isStructEnd()) {
                    depth--;
                } else if (token == JsonToken.FIELD_NAME || token == JsonToken.VALUE_STRING) {
                    requireValidUnicode(parser.getText());
                } else if (token.isNumeric() && !Double.isFinite(parser.getDoubleValue())) {
                    throw new IOException("Non-finite number");
                }
                finished = depth == 0;
            }
            if (!finished) {
                throw new IOException("Missing or incomplete JSON value");
            }
        }
    }

    private static void requireValidUnicode(String value) throws IOException {
        for (int index = 0; index < value.length();) {
            int codePoint = value.codePointAt(index);
            if (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE) {
                throw new IOException("Unpaired Unicode surrogate");
            }
            index += Character.charCount(codePoint);
        }
    }

    private String encode(JsonNode body) {
        try {
            return json.writeValueAsString(body);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Cannot persist command response", exception);
        }
    }

    private JsonNode decode(String body) {
        try {
            return responseReader.readTree(body);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Invalid persisted command response", exception);
        }
    }

    public record CommandKey(String projectId, String principal, String operation, String idempotencyKey,
                             String targetPath) {
        public CommandKey {
            if (idempotencyKey == null || idempotencyKey.isBlank()) {
                throw new PlatformException(400, "INVALID_REQUEST", "缺少 Idempotency-Key");
            }
            if (projectId == null || projectId.isBlank() || principal == null || principal.isBlank()
                || operation == null || operation.isBlank() || targetPath == null || !targetPath.startsWith("/poc/v1/")) {
                throw new IllegalArgumentException("Missing trusted platform command context");
            }
        }
    }

    public record Outcome(int status, JsonNode body, String resourceRef) {
        public Outcome {
            if (status < 200 || status >= 300) {
                throw new IllegalArgumentException("Command failures must be thrown to roll back the transaction");
            }
            Objects.requireNonNull(body, "A platform command response must have a JSON body");
        }
    }

    private record StoredCommand(String targetPath, String bodyHash, String state, String resourceRef,
                                 Integer responseStatus, String responseJson) {}
}
