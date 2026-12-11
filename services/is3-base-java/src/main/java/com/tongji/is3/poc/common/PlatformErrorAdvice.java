package com.tongji.is3.poc.common;

import com.tongji.is3.poc.generated.model.Error;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public final class PlatformErrorAdvice {
    @ExceptionHandler(PlatformException.class)
    public ResponseEntity<Error> handlePlatformError(PlatformException error) {
        var response = ResponseEntity.status(error.status());
        if (error.status().value() == 401) {
            response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        }
        return response.body(new Error(error.code(), error.getMessage(), error.fields(),
            error.status().value() == 503, error.details()));
    }
}
