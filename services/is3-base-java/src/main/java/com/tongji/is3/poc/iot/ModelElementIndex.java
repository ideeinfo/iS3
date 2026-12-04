package com.tongji.is3.poc.iot;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** Names and native node identifiers only. Geometry arrays and embedded textures are skipped. */
final class ModelElementIndex {
    private static final Pattern ASCII_MODEL = Pattern.compile("^\\s*Model:\\s*(\\d+)\\s*,\\s*\"(?:Model::)?([^\"]*)\"");
    private final ObjectMapper json;

    ModelElementIndex(ObjectMapper json) { this.json = json; }

    Set<String> read(Path file) throws IOException {
        var names = new HashSet<String>();
        try (var input = new RandomAccessFile(file.toFile(), "r")) {
            byte[] prefix = new byte[24];
            input.readFully(prefix);
            String magic = new String(prefix, StandardCharsets.ISO_8859_1);
            if (magic.startsWith("Kaydara FBX Binary")) {
                input.seek(23);
                boolean wide = Integer.reverseBytes(input.readInt()) >= 7500;
                scanFbx(input, input.length(), wide, false, names);
            } else if (magic.startsWith("glTF") || magic.stripLeading().startsWith("{")) {
                try (var stream = Files.newInputStream(file)) {
                    if (magic.startsWith("glTF")) stream.skipNBytes(20);
                    try (var parser = json.getFactory().createParser(stream)) { readGltf(parser, names); }
                }
            } else {
                try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        var model = ASCII_MODEL.matcher(line);
                        if (model.find()) { names.add("node:" + model.group(1)); names.add(model.group(2)); }
                    }
                }
            }
        }
        return Set.copyOf(names);
    }

    private void readGltf(JsonParser parser, Set<String> names) throws IOException {
        if (parser.nextToken() != JsonToken.START_OBJECT) throw new IOException("Invalid glTF");
        while (parser.nextToken() == JsonToken.FIELD_NAME) {
            var field = parser.currentName();
            var token = parser.nextToken();
            if (!"nodes".equals(field) || token != JsonToken.START_ARRAY) { parser.skipChildren(); continue; }
            int index = 0;
            while (parser.nextToken() == JsonToken.START_OBJECT) {
                JsonNode node = json.readTree(parser);
                names.add("node:" + index++);
                if (node.path("name").isTextual()) names.add(node.get("name").textValue());
                var key = node.path("extras").path("objectId");
                if (key.isValueNode() && !key.isNull()) names.add(key.asText());
            }
        }
    }

    private static long unsigned(RandomAccessFile input, boolean wide) throws IOException {
        return wide ? Long.reverseBytes(input.readLong()) : Integer.toUnsignedLong(Integer.reverseBytes(input.readInt()));
    }

    private static void scanFbx(RandomAccessFile f, long boundary, boolean wide, boolean objects, Set<String> names) throws IOException {
        int header = wide ? 25 : 13;
        while (f.getFilePointer() + header <= boundary) {
            long start = f.getFilePointer();
            long end = unsigned(f, wide);
            if (end == 0) return;
            long count = unsigned(f, wide);
            long bytes = unsigned(f, wide);
            int length = f.readUnsignedByte();
            if (end <= start || end > boundary || bytes < 0 || bytes > end - f.getFilePointer() - length)
                throw new IOException("Invalid FBX node bounds");
            byte[] text = new byte[length];
            f.readFully(text);
            String name = new String(text, StandardCharsets.UTF_8);
            long propertiesEnd = f.getFilePointer() + bytes;
            if (!objects && "Objects".equals(name)) {
                f.seek(propertiesEnd);
                scanFbx(f, end, wide, true, names);
            } else if (objects && "Model".equals(name) && count >= 2 && f.readByte() == 'L') {
                names.add("node:" + Long.reverseBytes(f.readLong()));
                if (f.readByte() == 'S') {
                    int size = Integer.reverseBytes(f.readInt());
                    if (size < 0 || size > propertiesEnd - f.getFilePointer()) throw new IOException("Invalid FBX model name");
                    if (size <= 4096) {
                        byte[] data = new byte[size];
                        f.readFully(data);
                        String label = new String(data, StandardCharsets.UTF_8);
                        int separator = label.indexOf('\0');
                        names.add(separator < 0 ? label : label.substring(0, separator));
                    }
                }
            }
            f.seek(end);
        }
    }
}
