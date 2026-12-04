package com.tongji.is3.poc.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.FileMeta;
import com.tongji.is3.poc.generated.model.Manifest;
import com.tongji.is3.poc.generated.model.RunRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

@Component
public class ProfessionalAdapter {
    private static final String PROJECT_HEADER = "X-IS3-Project";
    private final RestClient rest;
    private final ObjectMapper json;
    private final String token;

    public ProfessionalAdapter(@Value("${PRO_ALGO_URL:http://127.0.0.1:28384/mock/pro/v1}") String url,
                               @Value("${IS3_PRO_WORKER_TOKEN:}") String token, ObjectMapper json) {
        this.token = token;
        this.json = json;
        var requestFactory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).build());
        requestFactory.setReadTimeout(Duration.ofSeconds(3));
        rest = RestClient.builder().baseUrl(url).requestFactory(requestFactory).build();
    }

    public Optional<TaskStatus> find(String projectId, String requestKey) {
        try {
            return Optional.of(invoke(() -> rest.get().uri("/tasks/by-request/{key}", requestKey)
                .header(PROJECT_HEADER, projectId)
                .headers(headers -> headers.setBearerAuth(token)).retrieve().body(TaskStatus.class)));
        } catch (HttpClientErrorException.NotFound missing) {
            return Optional.empty();
        }
    }

    public TaskStatus submit(String projectId, String requestKey, RunRequest run, List<FileMeta> inputs, ExecutionContext context) {
        var payload = convertKeys(json.valueToTree(new SubmitRequest(requestKey, run, inputs, context)),
            PropertyNamingStrategies.SnakeCaseStrategy.INSTANCE::translate);
        return invoke(() -> rest.post().uri("/tasks").header(PROJECT_HEADER, projectId)
            .headers(headers -> headers.setBearerAuth(token))
            .body(payload).retrieve().body(TaskStatus.class));
    }

    public TaskStatus status(String projectId, String taskId) {
        try {
            return invoke(() -> rest.get().uri("/tasks/{id}", taskId)
                .header(PROJECT_HEADER, projectId)
                .headers(headers -> headers.setBearerAuth(token)).retrieve().body(TaskStatus.class));
        } catch (HttpClientErrorException.NotFound missing) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "专业服务找不到已受理任务");
        }
    }

    public List<Manifest> results(String projectId, String taskId) {
        try {
            JsonNode payload = invoke(() -> rest.get().uri("/tasks/{id}/results", taskId)
                .header(PROJECT_HEADER, projectId)
                .headers(headers -> headers.setBearerAuth(token)).retrieve().body(JsonNode.class));
            return List.of(json.convertValue(convertKeys(payload, ProfessionalAdapter::toCamel), Manifest[].class));
        } catch (HttpClientErrorException.NotFound missing) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "专业服务找不到已受理任务成果");
        } catch (IllegalArgumentException invalid) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "专业成果结构无效");
        }
    }

    private JsonNode convertKeys(JsonNode node, UnaryOperator<String> name) {
        if (node.isObject()) {
            var converted = json.createObjectNode();
            node.fields().forEachRemaining(field -> converted.set(name.apply(field.getKey()), convertKeys(field.getValue(), name)));
            return converted;
        }
        if (node.isArray()) {
            var converted = json.createArrayNode();
            node.forEach(element -> converted.add(convertKeys(element, name)));
            return converted;
        }
        return node;
    }

    private static String toCamel(String key) {
        var result = new StringBuilder();
        boolean capitalize = false;
        for (char letter : key.toCharArray()) {
            if (letter == '_') {
                capitalize = true;
            } else {
                result.append(capitalize ? Character.toUpperCase(letter) : letter);
                capitalize = false;
            }
        }
        return result.toString();
    }

    private <T> T invoke(Supplier<T> supplier) {
        if (token.isBlank()) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "专业服务缺少内部鉴权");
        }
        try {
            T result = supplier.get();
            if (result == null) {
                throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "专业服务未返回响应内容");
            }
            return result;
        } catch (HttpClientErrorException.NotFound missing) {
            throw missing;
        } catch (HttpClientErrorException.Conflict conflict) {
            throw new PlatformException(409, "VERSION_CONFLICT", "专业服务已登记不同的同名任务");
        } catch (HttpClientErrorException.UnprocessableEntity invalid) {
            throw new PlatformException(422, "MISSING_INPUT", "专业服务拒绝该任务的输入资料");
        } catch (RestClientException unavailable) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "专业服务暂不可用");
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record TaskStatus(String requestKey, String taskId, String status, OffsetDateTime updatedAt,
                             String serviceVersion) {}

    public record AssetRole(String role, String assetId, String version, String simulationTime) {}

    public record ExecutionContext(String projectId, String configurationVersion, String serviceId, String serviceVersion,
                                   String objectId, String resultId, List<FileMeta> outputFiles, int sourceSchema,
                                   List<AssetRole> inputRoles, List<AssetRole> outputRoles) {}
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private record SubmitRequest(String requestKey, RunRequest run, List<FileMeta> inputFiles, ExecutionContext executionContext) {}
}
