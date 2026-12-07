package com.a2ui.springboot.exception;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record ApiErrorResponse(
        Instant timestamp,
        int status,
        String code,
        String message,
        String path,
        List<FieldErrorDetail> fieldErrors) {

    public record FieldErrorDetail(String field, String message) {
    }

    public static ApiErrorResponse of(ErrorCode errorCode, String message, String path) {
        return new ApiErrorResponse(
                Instant.now(),
                errorCode.getStatus().value(),
                errorCode.name(),
                resolveMessage(errorCode, message),
                path,
                null);
    }

    public static ApiErrorResponse of(
            ErrorCode errorCode,
            String message,
            String path,
            List<FieldErrorDetail> fieldErrors) {
        return new ApiErrorResponse(
                Instant.now(),
                errorCode.getStatus().value(),
                errorCode.name(),
                resolveMessage(errorCode, message),
                path,
                (fieldErrors == null || fieldErrors.isEmpty()) ? null : List.copyOf(fieldErrors));
    }

    private static String resolveMessage(ErrorCode errorCode, String message) {
        return (message != null && !message.isBlank()) ? message : errorCode.getDefaultMessage();
    }
}
