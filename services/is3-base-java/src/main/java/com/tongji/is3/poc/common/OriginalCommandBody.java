package com.tongji.is3.poc.common;

import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

@ControllerAdvice
public final class OriginalCommandBody extends RequestBodyAdviceAdapter {
    static final String KEY_HEADER = "Idempotency-Key";
    static final String REQUEST_ATTRIBUTE = OriginalCommandBody.class.getName();
    private static final int MAX_BODY_BYTES = 8 * 1024 * 1024;

    private final HttpServletRequest request;

    public OriginalCommandBody(HttpServletRequest request) {
        this.request = request;
    }

    @Override
    public boolean supports(MethodParameter parameter, Type targetType,
                            Class<? extends HttpMessageConverter<?>> converterType) {
        return request.getRequestURI().startsWith(request.getContextPath() + "/poc/v1/")
            && request.getHeader(KEY_HEADER) != null;
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage input, MethodParameter parameter, Type targetType,
                                           Class<? extends HttpMessageConverter<?>> converterType) throws IOException {
        MediaType contentType = input.getHeaders().getContentType();
        if (contentType == null || !MediaType.APPLICATION_JSON.isCompatibleWith(contentType)) {
            return input;
        }
        // Spring calls the body advice after the session and role checks. Hash the original bytes, including any
        // extra fields, trailing tokens or duplicate keys that would be lost when binding a Java record.
        byte[] body = input.getBody().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            throw new PlatformException(413, "PAYLOAD_TOO_LARGE", "Command JSON exceeds 8 MiB");
        }
        request.setAttribute(REQUEST_ATTRIBUTE, body);
        return new HttpInputMessage() {
            @Override
            public InputStream getBody() {
                return new ByteArrayInputStream(body);
            }

            @Override
            public HttpHeaders getHeaders() {
                return input.getHeaders();
            }
        };
    }
}
