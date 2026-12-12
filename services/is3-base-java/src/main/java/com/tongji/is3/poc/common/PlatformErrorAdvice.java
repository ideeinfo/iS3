package com.tongji.is3.poc.common;

import com.tongji.is3.poc.generated.model.Error;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public final class PlatformErrorAdvice {
    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    public ResponseEntity<Error> handleProjectWrite(org.springframework.dao.DataAccessException failure) {
        if (failure.getMostSpecificCause() instanceof java.sql.SQLException sql) {
            if ("P3101".equals(sql.getSQLState()))
                return handlePlatformError(new PlatformException(409, "PROJECT_ARCHIVED", "工程已归档，请先恢复工程"));
            if ("P3102".equals(sql.getSQLState()))
                return handlePlatformError(new PlatformException(409, "PROJECT_BUSY", "有任务正在执行，请完成或取消后归档"));
        }
        throw failure;
    }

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
