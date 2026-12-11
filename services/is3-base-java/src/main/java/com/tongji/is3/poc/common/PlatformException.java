package com.tongji.is3.poc.common;

import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatusCode;

public final class PlatformException extends RuntimeException {
    private final HttpStatusCode status;
    private final String code;
    private final List<String> fields;
    private final Map<String, Object> details;

    public PlatformException(int status, String code, String message) {
        this(status, code, message, List.of());
    }

    public PlatformException(int status, String code, String message, List<String> fields) {
        this(status, code, message, fields, null);
    }

    public PlatformException(int status, String code, String message, List<String> fields, Map<String, Object> details) {
        super(message);
        this.status = HttpStatusCode.valueOf(status);
        this.code = code;
        this.fields = List.copyOf(fields);
        this.details = details == null ? null : Map.copyOf(details);
    }

    public HttpStatusCode status() {
        return status;
    }

    public String code() {
        return code;
    }

    public Map<String, Object> details() {
        return details;
    }

    public List<String> fields() {
        return fields;
    }
}
