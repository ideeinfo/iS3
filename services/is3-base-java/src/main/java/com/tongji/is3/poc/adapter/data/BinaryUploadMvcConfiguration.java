package com.tongji.is3.poc.adapter.data;

import java.io.IOException;
import java.util.List;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.ResourceHttpMessageConverter;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration(proxyBeanMethods = false)
public class BinaryUploadMvcConfiguration implements WebMvcConfigurer {
    @Override
    public void extendMessageConverters(List<HttpMessageConverter<?>> converters) {
        // 契约生成的入参是 Resource。Spring 的默认转换器会在进入控制器前把整个原件读入堆。
        converters.add(0, new ResourceHttpMessageConverter() {
            @Override
            public boolean canRead(Class<?> type, MediaType mediaType) {
                return type == Resource.class && mediaType != null
                    && MediaType.APPLICATION_OCTET_STREAM.isCompatibleWith(mediaType);
            }

            @Override
            public boolean canWrite(Class<?> type, MediaType mediaType) { return false; }

            @Override
            protected Resource readInternal(Class<? extends Resource> type, HttpInputMessage input) throws IOException {
                return super.readInternal(InputStreamResource.class, input);
            }
        });
    }
}
