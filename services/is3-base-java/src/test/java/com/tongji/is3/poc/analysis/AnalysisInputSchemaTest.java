package com.tongji.is3.poc.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.common.PlatformException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnalysisInputSchemaTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void verifiesNestedDefinitionsAndRejectsInvalidInputs() throws Exception {
        var definition = json.readTree("""
            {"type":"object","required":["steps","options"],"properties":{
                "steps":{"type":"integer","minimum":1,"maximum":72},
                "options":{"type":"object","required":["scale"],"properties":{
                    "scale":{"type":"number","enum":[1,2.5]},
                    "labels":{"type":"array","items":{"type":"string","maxLength":4},"maxItems":2}
                }}
            }}
            """);
        AnalysisInputSchema.checkDefinition(definition);
        var good = json.readTree("""
            {"steps":7,"options":{"scale":2.5,"labels":["河道","AB"]}}
            """);
        assertThat(AnalysisInputSchema.validate(definition, good)).isEqualTo(good);
        for (String value : new String[] { "{}", "{\"steps\":73,\"options\":{\"scale\":2.5}}",
            "{\"steps\":1.2,\"options\":{\"scale\":2.5}}", "{\"steps\":1,\"options\":{\"scale\":5}}",
            "{\"steps\":1,\"options\":{\"scale\":1,\"extra\":true}}" }) {
            assertThatThrownBy(() -> AnalysisInputSchema.validate(definition, json.readTree(value)))
                .isInstanceOf(PlatformException.class).satisfies(error ->
                    assertThat(((PlatformException) error).code()).isEqualTo("INVALID_ANALYSIS_PARAMETERS"));
        }
    }

    @Test
    void rejectsExternalReferencesAndUnsupportedDefaults() throws Exception {
        for (String definition : new String[] { """
            {"type":"object","properties":{"x":{"$ref":"https://example.invalid/schema"}}}
            """, """
            {"type":"object","additionalProperties":true,"properties":{}}
            """, """
            {"type":"object","properties":{"x":{"type":"number","minimum":0,"default":-1}}}
            """ }) {
            assertThatThrownBy(() -> AnalysisInputSchema.checkDefinition(json.readTree(definition)))
                .isInstanceOf(PlatformException.class);
        }
    }
}
