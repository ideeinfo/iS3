package com.tongji.is3.poc.adapter.data;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.ResourceHttpMessageConverter;
import org.springframework.mock.http.MockHttpInputMessage;

class BinaryUploadMvcConfigurationTest {
    @Test
    void handsOriginalStreamToStorageWithoutBufferingOrChangingDownloadHandling() throws Exception {
        var converters = new ArrayList<HttpMessageConverter<?>>();
        new BinaryUploadMvcConfiguration().extendMessageConverters(converters);
        var binary = (ResourceHttpMessageConverter) converters.getFirst();
        var source = new ByteArrayInputStream(new byte[]{1, 2, 3});
        assertThat(binary.canRead(Resource.class, MediaType.APPLICATION_OCTET_STREAM)).isTrue();
        assertThat(binary.canRead(Resource.class, MediaType.APPLICATION_JSON)).isFalse();
        assertThat(binary.canWrite(Resource.class, MediaType.APPLICATION_OCTET_STREAM)).isFalse();

        Resource request = binary.read(Resource.class, new MockHttpInputMessage(source));
        assertThat(request).isInstanceOf(InputStreamResource.class);
        assertThat(source.available()).isEqualTo(3);
        assertThat(request.getInputStream().readAllBytes()).containsExactly(1, 2, 3);
    }
}
