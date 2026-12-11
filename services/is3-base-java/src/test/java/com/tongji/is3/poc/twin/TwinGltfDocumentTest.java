package com.tongji.is3.poc.twin;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TwinGltfDocumentTest {
    private final ObjectMapper json = new ObjectMapper();
    @TempDir Path directory;

    @Test
    void preservesComponentMappingForBothTextAndBinaryModels() throws Exception {
        String source = """
            {"asset":{"version":"2.0"},"nodes":[{"extras":{"objectId":"ENT-01","customModelId":"BIM-ENT-NORTH-01"}}]}
            """;
        var gltf = Files.writeString(directory.resolve("entrance.gltf"), source, StandardCharsets.UTF_8);
        int padding = (4 - source.getBytes(StandardCharsets.UTF_8).length % 4) % 4;
        byte[] document = (source + " ".repeat(padding)).getBytes(StandardCharsets.UTF_8);
        var data = ByteBuffer.allocate(20 + document.length).order(ByteOrder.LITTLE_ENDIAN)
            .put("glTF".getBytes(StandardCharsets.US_ASCII)).putInt(2).putInt(20 + document.length)
            .putInt(document.length).putInt(0x4e4f534a).put(document);
        var glb = Files.write(directory.resolve("entrance.glb"), data.array());
        var result = TwinGroupService.readGltfDocument(json, glb);
        assertThat(result).isEqualTo(TwinGroupService.readGltfDocument(json, gltf));
        assertThat(result.at("/nodes/0/extras/customModelId").asText()).isEqualTo("BIM-ENT-NORTH-01");
        data.putInt(12, document.length + 4);
        Files.write(glb, data.array());
        assertThatThrownBy(() -> TwinGroupService.readGltfDocument(json, glb))
            .isInstanceOf(IOException.class).hasMessageContaining("GLB");
    }
}
