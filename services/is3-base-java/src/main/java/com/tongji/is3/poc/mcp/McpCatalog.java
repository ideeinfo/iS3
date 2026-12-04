package com.tongji.is3.poc.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.is3.poc.generated.model.McpCapabilityManifest;
import com.tongji.is3.poc.generated.model.McpCapabilityManifestServersInner;
import com.tongji.is3.poc.generated.model.McpCapabilityManifestServersInner.OwnerPartyEnum;
import com.tongji.is3.poc.generated.model.McpCapabilityManifestServersInner.TransportEnum;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;

@Component
class McpCatalog {
    static final String ROOT = "/mcp";
    static final String BASE = "/mcp/is3-base";
    static final String IOT = "/mcp/iot-twin";
    static final String DUTY = "/mcp/duty";
    static final String PRO = "/mcp/pro-algo";

    private final ObjectMapper json;
    private final JsonNode openApi;
    private final McpCapabilityManifest manifest;

    McpCatalog(ObjectMapper json, @Value("${is3.mcp.suitgp-endpoint:}") String suitgpEndpoint) throws IOException {
        this.json = json;
        try (var input = new ClassPathResource("platform.openapi.json").getInputStream()) {
            openApi = json.readTree(input);
        }
        JsonNode example = openApi.at("/paths/~1mcp~1manifest/get/responses/200/content/application~1json/example");
        McpCapabilityManifest authority = json.treeToValue(example, McpCapabilityManifest.class);
        var servers = new java.util.ArrayList<>(authority.servers());
        if (!suitgpEndpoint.isBlank()) {
            servers.replaceAll(server -> server.ownerParty() == OwnerPartyEnum.CHENGJIAN
                ? new McpCapabilityManifestServersInner(server.serverId(), server.ownerParty(),
                    server.transport(), suitgpEndpoint, server.capabilities()) : server);
        }
        servers.add(new McpCapabilityManifestServersInner("is3-duty-mcp", OwnerPartyEnum.OURS,
            TransportEnum.STREAMABLE_HTTP, DUTY, List.of("searchPlans")));
        manifest = new McpCapabilityManifest(authority.protocolVersion(), authority.hostTarget(),
            authority.writeGuardrail(), servers);
    }

    McpCapabilityManifest manifest() {
        return manifest;
    }

    ObjectNode schemaForPost(String relativePath) {
        return schemaFor(openApi.path("paths").path(relativePath).path("post").path("requestBody")
            .path("content").path("application/json").path("schema"));
    }

    private ObjectNode schemaFor(JsonNode original) {
        ObjectNode definitions = json.createObjectNode();
        ObjectNode schema = (ObjectNode) replaceRefs(unref(original), definitions);
        if (!definitions.isEmpty()) {
            schema.set("$defs", definitions);
        }
        return schema;
    }

    private JsonNode unref(JsonNode node) {
        return node.has("$ref") ? openApi.at(node.required("$ref").asText().substring(1)) : node;
    }

    private JsonNode replaceRefs(JsonNode node, ObjectNode definitions) {
        if (node.isObject()) {
            ObjectNode result = json.createObjectNode();
            node.fields().forEachRemaining(entry -> {
                if ("$ref".equals(entry.getKey())) {
                    String reference = entry.getValue().asText();
                    if (!reference.startsWith("#/components/schemas/")) {
                        throw new IllegalStateException("MCP schema references an unsupported component");
                    }
                    String name = reference.substring(reference.lastIndexOf('/') + 1);
                    if (!definitions.has(name)) {
                        definitions.putNull(name);
                        definitions.set(name, replaceRefs(openApi.at(reference.substring(1)), definitions));
                    }
                    result.put("$ref", "#/$defs/" + name);
                } else {
                    result.set(entry.getKey(), replaceRefs(entry.getValue(), definitions));
                }
            });
            return result;
        }
        if (node.isArray()) {
            var array = json.createArrayNode();
            node.forEach(item -> array.add(replaceRefs(item, definitions)));
            return array;
        }
        return node;
    }
}
