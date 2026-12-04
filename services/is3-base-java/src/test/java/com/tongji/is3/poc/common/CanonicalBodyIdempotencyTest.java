package com.tongji.is3.poc.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CanonicalBodyIdempotencyTest {
    @Test
    void hashesRfc8785NumbersAndSortedMembers() {
        assertThat(hash("{\"z\":4.50,\"b\":1E30,\"a\":333333333.33333329}"))
            .isEqualTo("a1786fa8b7479241373acff7d1503bf3fd814033f6fdf4cac6c95e003ea96ace")
            .isEqualTo(hash("{\n\"a\":333333333.3333333,\"b\":1e+30,\"z\":4.5\n}"));
    }

    @Test
    void hashesUtf8AfterSortingByUtf16CodeUnits() {
        assertThat(hash("{\"🌊\":4,\"€\":3,\"1\":1,\"ö\":2}"))
            .isEqualTo("74022bd51d259e3fe516d5120a12f1773b9dfd05b396eec1e1ee548a03b6c2f8")
            .isEqualTo(hash("{\"1\":1,\"\\u00f6\":2,\"\\u20ac\":3,\"\\ud83c\\udf0a\":4}"));
    }

    @Test
    void arrayOrderAndNumericStringTypesRemainSignificant() {
        assertThat(hash("{\"samples\":[0,1]}"))
            .isNotEqualTo(hash("{\"samples\":[1,0]}"))
            .isNotEqualTo(hash("{\"samples\":[\"0\",1]}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{} {}", "{\"x\":null,\"x\":1}", "{\"x\":1e400}", "\"\\ud800\"",
        "{\"\\udfff\":1}", "{\"x\":01}"})
    void rejectsInputOutsideIJson(String body) {
        assertThatThrownBy(() -> hash(body)).isInstanceOf(PlatformException.class);
    }

    @Test
    void rejectsMalformedUtf8() {
        byte[] invalid = {'"', (byte) 0xC3, '(', '"'};
        assertThatThrownBy(() -> IdempotencyAspect.canonicalBodySha256(invalid)).isInstanceOf(PlatformException.class);
    }

    private static String hash(String body) {
        return IdempotencyAspect.canonicalBodySha256(body.getBytes(StandardCharsets.UTF_8));
    }
}
