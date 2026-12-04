package com.tongji.is3.poc.offline;

import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;

@ControllerAdvice(assignableTypes = OfflineController.class)
public class OfflineUploadLimit extends RequestBodyAdviceAdapter {
    @Override
    public boolean supports(MethodParameter parameter, Type type, Class<? extends HttpMessageConverter<?>> converter) {
        return parameter.getMethod() != null && "putOfflineFile".equals(parameter.getMethod().getName());
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage message, MethodParameter parameter, Type type,
                                          Class<? extends HttpMessageConverter<?>> converter) throws IOException {
        if (message.getHeaders().getContentLength() > OfflineFileStore.MAX_FILE_BYTES) {
            throw OfflineFileStore.tooLarge();
        }
        InputStream source = message.getBody();
        var limited = new FilterInputStream(source) {
            private int remaining = OfflineFileStore.MAX_FILE_BYTES;

            @Override
            public int read() throws IOException {
                int next = in.read();
                if (next >= 0 && remaining-- <= 0) {
                    throw OfflineFileStore.tooLarge();
                }
                return next;
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                int count = in.read(buffer, offset, Math.min(length, remaining + 1));
                if (count > remaining) {
                    throw OfflineFileStore.tooLarge();
                }
                if (count > 0) {
                    remaining -= count;
                }
                return count;
            }
        };
        return new HttpInputMessage() {
            @Override
            public InputStream getBody() { return limited; }

            @Override
            public HttpHeaders getHeaders() { return message.getHeaders(); }
        };
    }
}
