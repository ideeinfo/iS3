package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Resolve registered codes, display names and aliases in the effective project revision. */
public final class HazardVocabulary {
    private static final JsonNode LEGACY;
    static {
        try (var file = HazardVocabulary.class.getResourceAsStream("/terminology/legacy-hazards.json")) {
            LEGACY = new ObjectMapper().readTree(file);
        } catch (IOException error) { throw new ExceptionInInitializerError(error); }
    }

    private final Map<String,String> byName = new HashMap<>();

    public HazardVocabulary(JsonNode vocabulary) {
        JsonNode entries = vocabulary.isMissingNode() ? LEGACY : vocabulary;
        if (!entries.isArray()) throw new IllegalArgumentException("灾种词表需要数组");
        var codes = new java.util.HashSet<String>();
        for (JsonNode entry : entries) {
            JsonNode ident = entry.path("code");
            if (!ident.isTextual() || ident.asText().isBlank() || !codes.add(key(ident.asText())))
                throw new IllegalArgumentException("灾种编码须填写且唯一");
            String code = ident.asText().strip();
            for (String field : List.of("code", "labelZh", "labelEn")) add(entry.path(field), code);
            JsonNode aliases = entry.path("aliases");
            if (!aliases.isMissingNode() && !aliases.isArray()) throw new IllegalArgumentException("灾种别名需要数组");
            aliases.forEach(name -> add(name, code));
        }
    }

    private static String key(String name) { return name.strip().toLowerCase(Locale.ROOT); }

    private void add(JsonNode name, String code) {
        if (!name.isTextual() || name.asText().isBlank()) throw new IllegalArgumentException("灾种名称和别名不能为空");
        String old = byName.putIfAbsent(key(name.asText()), code);
        if (old != null && !old.equals(code)) throw new IllegalArgumentException("同一灾种名称或别名不能指向不同编码");
    }

    public String normalize(String value) {
        return value == null ? "" : byName.getOrDefault(key(value), key(value));
    }
}
