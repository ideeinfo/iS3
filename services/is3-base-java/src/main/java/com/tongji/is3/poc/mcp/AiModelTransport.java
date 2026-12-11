package com.tongji.is3.poc.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.is3.poc.adapter.data.IntegrationConfigService.AiConnection;
import com.tongji.is3.poc.common.PlatformException;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

@Component
class AiModelTransport {
    private static final int MAX_BODY = 2 * 1024 * 1024;
    private static final int MAX_DELTA = 24_000;
    private final ObjectMapper json;

    AiModelTransport(ObjectMapper json) {
        this.json = json;
    }

    ObjectNode decide(AiConnection route, ArrayNode messages, ArrayNode tools, int tokens) {
        ObjectNode input = turn(route, messages, tokens).put("stream", false);
        if (!tools.isEmpty()) {
            input.set("tools", tools);
            input.put("tool_choice", "auto");
        }
        JsonNode result = exchange(route, "/chat/completions", input);
        JsonNode message = result.path("choices").path(0).path("message");
        if (!message.isObject()) throw failure("AI_INVALID_RESPONSE", "模型未返回可用的消息");
        return (ObjectNode) message;
    }

    void stream(AiConnection route, ArrayNode messages, Consumer<String> receive) {
        ObjectNode body = turn(route, messages, 640).put("stream", true);
        HttpURLConnection connection = null;
        try {
            connection = open(route, "/chat/completions", body, "text/event-stream");
            if (!String.valueOf(connection.getContentType()).startsWith("text/event-stream")) {
                throw failure("AI_INVALID_STREAM", "模型未返回流式响应");
            }
            try (var buffer = new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                receiveStream(buffer, receive);
            }
        } catch (IOException failed) {
            throw failure("AI_STREAM_UNAVAILABLE", "模型流式响应暂不可用");
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private void receiveStream(BufferedReader reader, Consumer<String> receive) throws IOException {
        var event = new StringBuilder();
        int bytes = 0;
        int characters = 0;
        boolean complete = false;
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(75).toNanos();
        while (System.nanoTime() < deadline) {
            String line = limitedLine(reader);
            if (line == null) break;
            bytes += line.length() + 1;
            if (bytes > MAX_BODY) throw failure("AI_STREAM_LIMIT", "模型响应超过限制");
            if (line.startsWith("data:")) {
                if (!event.isEmpty()) event.append('\n');
                event.append(line.substring(5).stripLeading());
            }
            if (!line.isEmpty() || event.isEmpty()) continue;
            String frame = event.toString();
            event.setLength(0);
            if ("[DONE]".equals(frame)) {
                complete = true;
                break;
            }
            JsonNode item = json.readTree(frame);
            if (item == null || item.has("error")) throw failure("AI_INVALID_STREAM", "模型流已中断");
            JsonNode choice = item.path("choices").path(0);
            String delta = choice.path("delta").path("content").asText("");
            if (delta.isEmpty() && item.path("response").isTextual()) delta = item.path("response").asText();
            if (!delta.isEmpty()) {
                characters += delta.length();
                if (characters > MAX_DELTA) throw failure("AI_STREAM_LIMIT", "模型回答超过限制");
                receive.accept(delta);
            }
            complete |= choice.path("finish_reason").isTextual() && !choice.path("finish_reason").asText().isBlank();
        }
        if (!complete || characters == 0) throw failure("AI_INVALID_STREAM", "模型流未完整返回回答");
    }

    private static String limitedLine(BufferedReader input) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int index = 0; index < 65_536; index++) {
            int value = input.read();
            if (value == -1) return line.isEmpty() ? null : line.toString();
            if (value == '\n') return line.toString();
            if (value != '\r') line.append((char) value);
        }
        throw failure("AI_STREAM_LIMIT", "模型流单条事件超过限制");
    }

    List<String> embed(AiConnection route, String model, List<String> inputs) {
        ObjectNode payload = json.createObjectNode().put("model", model);
        payload.set("input", json.valueToTree(inputs));
        if (route.provider().equals("openai")) payload.put("dimensions", 1024);
        JsonNode response = exchange(route, "/embeddings", payload);
        JsonNode values = response.path("data");
        if (!values.isArray() || values.size() != inputs.size()) throw failure("AI_EMBEDDING_RESPONSE", "向量服务返回的数量不匹配");
        var result = new ArrayList<String>(java.util.Collections.nCopies(inputs.size(), null));
        for (int position = 0; position < values.size(); position++) {
            JsonNode row = values.get(position);
            int index = row.path("index").asInt(position);
            JsonNode vector = row.path("embedding");
            if (index < 0 || index >= result.size() || result.get(index) != null || !vector.isArray() || vector.size() != 1024) {
                throw failure("AI_EMBEDDING_RESPONSE", "向量服务返回的维数或序号不匹配");
            }
            for (JsonNode number : vector) {
                if (!number.isNumber() || !Float.isFinite(number.floatValue())) {
                    throw failure("AI_EMBEDDING_RESPONSE", "向量服务返回了无效数值");
                }
            }
            result.set(index, vector.toString());
        }
        return List.copyOf(result);
    }

    private ObjectNode turn(AiConnection route, ArrayNode messages, int tokens) {
        var data = json.createObjectNode().put("model", route.model())
            .put(route.provider().equals("openai") ? "max_completion_tokens" : "max_tokens", tokens);
        if (route.provider().equals("cloudflare_ai") && route.model().startsWith("@cf/deepseek-ai/deepseek-v4")) {
            data.put("reasoning_effort", "none");
        }
        data.set("messages", messages);
        return data;
    }

    private JsonNode exchange(AiConnection route, String endpoint, JsonNode data) {
        HttpURLConnection connection = null;
        try {
            connection = open(route, endpoint, data, "application/json");
            try (InputStream input = connection.getInputStream()) {
                byte[] raw = input.readNBytes(MAX_BODY + 1);
                if (raw.length > MAX_BODY) throw failure("AI_RESPONSE_LIMIT", "模型响应超过限制");
                JsonNode parsed = json.readTree(raw);
                if (parsed == null || !parsed.isObject()) throw failure("AI_INVALID_RESPONSE", "模型未返回有效 JSON");
                if (parsed.has("error")) throw failure("AI_INVALID_RESPONSE", "模型服务拒绝了请求");
                if (parsed.path("result").isObject()) return parsed.path("result");
                return parsed;
            }
        } catch (IOException failed) {
            throw failure("AI_PROVIDER_UNAVAILABLE", "模型连接暂不可用");
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static HttpURLConnection open(AiConnection route, String endpoint, JsonNode data, String accept) throws IOException {
        var connection = (HttpURLConnection) java.net.URI.create(route.endpoint() + endpoint).toURL().openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(5_000);
            connection.setReadTimeout(23_000);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Authorization", "Bearer " + route.credential());
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            connection.setRequestProperty("Accept", accept);
            byte[] bytes = data.toString().getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(bytes.length);
            connection.setDoOutput(true);
            try (var output = connection.getOutputStream()) {
                output.write(bytes);
            }
            int status = connection.getResponseCode();
            if (status == 429) throw failure("AI_RATE_LIMIT", "模型服务已达到调用限额");
            if (status == 401 || status == 403) throw failure("AI_CREDENTIAL_REJECTED", "模型服务拒绝了凭据或模型权限");
            if (status == 400 || status == 422) throw failure("AI_PROTOCOL_REJECTED", "模型服务拒绝了本次协议参数");
            if (status != 200) throw failure("AI_PROVIDER_UNAVAILABLE", "模型服务暂不可用");
            return connection;
        } catch (IOException | RuntimeException error) {
            connection.disconnect();
            throw error;
        }
    }

    static PlatformException failure(String code, String message) {
        return new PlatformException(503, code, message);
    }
}
