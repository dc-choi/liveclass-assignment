package com.liveclassassignment.common.web;

import com.liveclassassignment.notification.application.NotificationNotFoundException;
import com.liveclassassignment.notification.domain.NotificationStateException;
import jakarta.validation.ConstraintViolationException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
@RequiredArgsConstructor
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final Clock clock;

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiErrorResponse> validation(MethodArgumentNotValidException e) {
        List<ApiErrorResponse.FieldError> fields = e.getBindingResult().getFieldErrors().stream()
            .map(fe -> new ApiErrorResponse.FieldError(fe.getField(), fe.getDefaultMessage()))
            .toList();
        return ResponseEntity.badRequest()
            .body(error(400, "VALIDATION_FAILED", "request validation failed", fields));
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ApiErrorResponse> missingHeader(MissingRequestHeaderException e) {
        return ResponseEntity.badRequest()
            .body(error(400, "MISSING_HEADER", "missing required header: " + e.getHeaderName()));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiErrorResponse> typeMismatch(MethodArgumentTypeMismatchException e) {
        return ResponseEntity.badRequest()
            .body(error(400, "TYPE_MISMATCH",
                "invalid value for parameter '" + e.getName() + "'"));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiErrorResponse> notReadable(HttpMessageNotReadableException e) {
        return ResponseEntity.badRequest()
            .body(error(400, "MALFORMED_BODY", "request body is malformed"));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiErrorResponse> illegalArgument(IllegalArgumentException e) {
        return ResponseEntity.badRequest()
            .body(error(400, "ILLEGAL_ARGUMENT", e.getMessage()));
    }

    /**
     * 도메인 상태 전이 가드 위반 — 클라이언트가 잘못된 상태에 액션을 요청한 경우.
     * 일반 IllegalStateException 은 catch-all(500) 로 떨어진다.
     */
    @ExceptionHandler(NotificationStateException.class)
    public ResponseEntity<ApiErrorResponse> notificationState(NotificationStateException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(error(409, "INVALID_STATE", e.getMessage()));
    }

    @ExceptionHandler(NotificationNotFoundException.class)
    public ResponseEntity<ApiErrorResponse> notFound(NotificationNotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
            .body(error(404, "NOTIFICATION_NOT_FOUND", e.getMessage()));
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiErrorResponse> constraintViolation(ConstraintViolationException e) {
        List<ApiErrorResponse.FieldError> fields = e.getConstraintViolations().stream()
            .map(cv -> new ApiErrorResponse.FieldError(
                cv.getPropertyPath().toString(),
                cv.getMessage()))
            .toList();
        return ResponseEntity.badRequest()
            .body(error(400, "VALIDATION_FAILED", "request parameter validation failed", fields));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorResponse> unexpected(Exception e) {
        log.error("unexpected error", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
            .body(error(500, "INTERNAL_ERROR", "unexpected error"));
    }

    private ApiErrorResponse error(int status, String code, String message) {
        return error(status, code, message, List.of());
    }

    private ApiErrorResponse error(int status, String code, String message,
                                    List<ApiErrorResponse.FieldError> fieldErrors) {
        return new ApiErrorResponse(LocalDateTime.now(clock), status, code, message, fieldErrors);
    }
}
