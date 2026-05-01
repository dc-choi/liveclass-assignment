package com.liveclassassignment.common.web;

import java.time.LocalDateTime;
import java.util.List;

public record ApiErrorResponse(
    LocalDateTime timestamp,
    int status,
    String code,
    String message,
    List<FieldError> fieldErrors
) {
    public record FieldError(String field, String message) {}

    public static ApiErrorResponse of(int status, String code, String message) {
        return new ApiErrorResponse(LocalDateTime.now(), status, code, message, List.of());
    }

    public static ApiErrorResponse of(int status, String code, String message, List<FieldError> fieldErrors) {
        return new ApiErrorResponse(LocalDateTime.now(), status, code, message, fieldErrors);
    }
}
