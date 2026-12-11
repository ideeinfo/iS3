package com.tongji.is3.poc.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.tongji.is3.poc.adapter.data.IntegrationConfigService;
import com.tongji.is3.poc.common.PlatformException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiModelTransportTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AiModelTransport client = new AiModelTransport(json);

    @ParameterizedTest
    @CsvSource({
        "openai,/v1,max_completion_tokens",
        "gemini,/v1beta/openai,max_tokens",
        "deepseek,/v1,max_tokens",
        "qwen,/compatible-mode/v1,max_tokens",
        "cloudflare_ai,/client/v4/accounts/test/ai/v1,max_tokens"
    })
    void sendsScopedToolRequestsAndAcceptsStreamedAnswers(String vendor, String prefix, String limitField) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new CopyOnWriteArrayList<Received>();
        server.createContext(prefix + "/chat/completions", connection -> {
            try (connection) {
                JsonNode body = json.readTree(connection.getRequestBody());
                requests.add(new Received(connection.getRequestMethod(), connection.getRequestURI().toString(),
                    connection.getRequestHeaders().getFirst("Authorization"), body));
                if (body.path("stream").asBoolean()) {
                    respond(connection, "text/event-stream", """
                        : 受控端心跳

                        data: {"choices":[{"delta":{"content":"观测"}}]}

                        data: {"choices":[{"delta":{"content":"值 12 mm"},"finish_reason":"stop"}]}

                        data: [DONE]

                        """);
                } else {
                    respond(connection, "application/json", """
                        {"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[
                            {"id":"call-1","type":"function","function":{"name":"get_recent_observations","arguments":"{\\"pointId\\":\\"QA-P1\\"}"}}
                        ]},"finish_reason":"tool_calls"}]}
                        """);
                }
            }
        });
        server.start();
        try {
            String credential = UUID.randomUUID().toString();
            var selected = new IntegrationConfigService.AiConnection(vendor,
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + prefix), "controlled-model", credential);
            var messages = json.createArrayNode();
            messages.addObject().put("role", "user").put("content", "请查询 QA-P1 的最新读数");
            var tools = json.createArrayNode();
            tools.addObject().put("type", "function").putObject("function").put("name", "get_recent_observations");
            var assistant = client.decide(selected, messages, tools, 150);
            assertThat(assistant.at("/tool_calls/0/function/name").asText()).isEqualTo("get_recent_observations");
            messages.add(assistant);
            messages.addObject().put("role", "tool").put("tool_call_id", "call-1").put("content", "12 mm");
            var deltas = new ArrayList<String>();
            client.stream(selected, messages, deltas::add);
            assertThat(deltas).containsExactly("观测", "值 12 mm");
            assertThat(requests).hasSize(2).allSatisfy(entry -> {
                assertThat(entry.method()).isEqualTo("POST");
                assertThat(entry.path()).isEqualTo(prefix + "/chat/completions");
                assertThat(entry.auth()).isEqualTo("Bearer " + credential);
                assertThat(entry.body().path("model").asText()).isEqualTo("controlled-model");
            });
            assertThat(requests.getFirst().body().path(limitField).asInt()).isEqualTo(150);
            assertThat(requests.getFirst().body().at("/tools/0/function/name").asText()).isEqualTo("get_recent_observations");
            assertThat(requests.getLast().body().at("/messages/2/tool_call_id").asText()).isEqualTo("call-1");
            assertThat(selected.toString()).doesNotContain(credential);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsIncompleteStreamsAndRejectsWrongVectorDimensions() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", connection -> {
            try (connection) {
                respond(connection, "text/event-stream", "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n");
            }
        });
        server.createContext("/embeddings", connection -> {
            try (connection) { respond(connection, "application/json", "{\"data\":[{\"index\":0,\"embedding\":[0,1]}]}"); }
        });
        server.start();
        try {
            var selected = new IntegrationConfigService.AiConnection("cloudflare_ai",
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "controlled-model", UUID.randomUUID().toString());
            assertThatThrownBy(() -> client.stream(selected, json.createArrayNode(), ignored -> {}))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("AI_INVALID_STREAM"));
            assertThatThrownBy(() -> client.embed(selected, "controlled-vector-model", List.of("预案片段")))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("AI_EMBEDDING_RESPONSE"));
        } finally {
            server.stop(0);
        }
    }

    private static void respond(HttpExchange connection, String contentType, String response) throws IOException {
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        connection.getResponseHeaders().set("Content-Type", contentType);
        connection.sendResponseHeaders(200, bytes.length);
        connection.getResponseBody().write(bytes);
    }

    private record Received(String method, String path, String auth, JsonNode body) {}
}
