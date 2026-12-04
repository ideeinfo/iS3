package com.tongji.is3.poc.common;

import java.util.List;
import org.springframework.http.HttpStatusCode;

public final class PlatformException extends RuntimeException {
    private final HttpStatusCode status;
    private final String code;
    private final List<String> fields;

    public PlatformException(int status, String code, String message) {
        this(status, code, message, List.of());
    }

    public PlatformException(int status, String code, String message, List<String> fields) {
        super(message);
        this.status = HttpStatusCode.valueOf(status);
        this.code = code;
        this.fields = List.copyOf(fields);
    }

    public HttpStatusCode status() {
        return status;
    }

    public String code() {
        return code;
    }

    public List<String> fields() {
        return fields;
    }
}
