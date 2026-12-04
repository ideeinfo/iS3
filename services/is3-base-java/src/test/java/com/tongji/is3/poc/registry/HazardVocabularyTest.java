package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class HazardVocabularyTest {
    @Test void projectOverridesAliasesAndDetectsAmbiguity() throws Exception {
        var json = new ObjectMapper();
        var terms = json.readTree("""
            [{"code":"slope","labelZh":"滑坡","labelEn":"Landslide","aliases":["soil slide"]}]
            """);
        var vocabulary = new HazardVocabulary(terms);
        assertThat(vocabulary.normalize(" LANDSLIDE ")).isEqualTo(vocabulary.normalize("滑坡")).isEqualTo("slope");
        assertThat(vocabulary.normalize("soil slide")).isEqualTo("slope");
        assertThat(vocabulary.normalize("暴雨内涝")).isEqualTo("暴雨内涝");
        assertThat(new HazardVocabulary(MissingNode.getInstance()).normalize("waterlogging")).isEqualTo("flood");
        ((com.fasterxml.jackson.databind.node.ArrayNode) terms).addObject().put("code","other").put("labelZh","滑坡").put("labelEn","other");
        assertThatThrownBy(() -> new HazardVocabulary(terms)).isInstanceOf(IllegalArgumentException.class);
    }
}
