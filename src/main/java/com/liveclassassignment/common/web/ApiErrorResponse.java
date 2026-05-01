package com.liveclassassignment.common.web;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 표준 에러 응답 포맷. timestamp 는 호출자(GlobalExceptionHandler) 가
 * 주입된 Clock 으로 결정한다 — 테스트에서 시간 이동 가능하도록 시계 의존성을
 * 외부화한다.
 */
public record ApiErrorResponse(
    LocalDateTime timestamp,
    int status,
    String code,
    String message,
    List<FieldError> fieldErrors
) {
    public record FieldError(String field, String message) {}
}
