package com.tongji.is3.poc.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.common.PlatformException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
class AnalysisWorkerClient {
    static final int MAX_INPUT_BYTES = 2 * 1024 * 1024;
    private static final int MAX_RESULT_BYTES = 4 * 1024 * 1024;

    private final ObjectMapper mapper;
    private final String endpoint;
    private final String token;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    AnalysisWorkerClient(ObjectMapper mapper, @Value("${IS3_ANALYSIS_WORKER_URL:}") String url,
                         @Value("${IS3_ANALYSIS_WORKER_TOKEN:}") String token) {
        this.mapper = mapper;
        this.endpoint = url.strip().replaceAll("/+$", "");
        this.token = token;
        if (!endpoint.isEmpty()) {
            URI target = URI.create(endpoint);
            if (!(target.getScheme().equals("http") || target.getScheme().equals("https"))
                || target.getHost() == null || target.getUserInfo() != null || target.getQuery() != null
                || target.getFragment() != null) throw new IllegalArgumentException("算力节点地址无效");
        }
    }

    boolean configured() {
        return !endpoint.isBlank() && !token.isBlank();
    }

    List<Profile> profiles() {
        if (!configured()) return List.of();
        JsonNode response = request("/profiles", null);
        if (!response.isArray()) throw unavailable();
        try {
            return mapper.readerForListOf(Profile.class).readValue(response);
        } catch (IOException invalid) {
            throw unavailable();
        }
    }

    JsonNode status() {
        if (!configured()) return mapper.valueToTree(Map.of("status", "unconfigured"));
        try {
            return request("/status", null);
        } catch (PlatformException failed) {
            return mapper.valueToTree(Map.of("status", "unavailable"));
        }
    }

    JsonNode run(AnalysisTasks.Task task, byte[] input) {
        var body = mapper.createObjectNode()
            .put("jobId", task.taskId().toString()).put("projectId", task.projectId())
            .put("operatorId", task.operatorId()).put("version", task.operatorVersion())
            .put("data", Base64.getEncoder().encodeToString(input));
        if (task.profileId() != null) body.put("profileId", task.profileId());
        body.set("parameters", task.parameters());
        JsonNode result = request("/run", body);
        if (!result.isObject()) throw unavailable();
        return result;
    }

    private JsonNode request(String route, JsonNode request) {
        if (!configured()) throw unavailable();
        var builder = HttpRequest.newBuilder(URI.create(endpoint + "/internal/analysis/v1" + route))
            .timeout(Duration.ofSeconds(23)).header("Authorization", "Bearer " + token).header("Accept", "application/json");
        if (request != null) {
            builder.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(request.toString()));
        }
        try {
            var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream input = response.body()) {
                int code = response.statusCode();
                if (code == 422) throw new PlatformException(422, "WORKER_INPUT_REJECTED", "计算节点拒绝了输入数据或参数");
                if (code != 200) throw unavailable();
                byte[] bytes = readBody(input);
                if (bytes.length > MAX_RESULT_BYTES) throw new PlatformException(422, "WORKER_RESULT_TOO_LARGE", "计算成果超过 4 MiB");
                JsonNode value = mapper.readTree(bytes);
                if (value == null) throw unavailable();
                return value;
            }
        } catch (IOException failed) {
            throw unavailable();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        }
    }

    private static byte[] readBody(InputStream input) throws IOException, InterruptedException {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var future = executor.submit(() -> input.readNBytes(MAX_RESULT_BYTES + 1));
            try {
                return future.get(7, TimeUnit.SECONDS);
            } catch (TimeoutException | java.util.concurrent.ExecutionException failed) {
                input.close();
                future.cancel(true);
                throw new IOException("计算节点响应超时或不可读");
            }
        }
    }

    private static PlatformException unavailable() {
        return new PlatformException(503, "ANALYSIS_WORKER_UNAVAILABLE", "计算节点暂不可用");
    }

    record Profile(String profileId, String transport, String label) {}
}
