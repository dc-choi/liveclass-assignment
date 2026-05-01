package com.liveclassassignment.notification.application.dto;

import com.liveclassassignment.notification.domain.NotificationChannel;
import com.liveclassassignment.notification.domain.NotificationType;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDateTime;

public record RegisterNotificationRequest(
    @NotNull Long recipientId,
    @NotNull NotificationType type,
    @NotNull NotificationChannel channel,
    @Size(max = 50) String referenceType,
    Long referenceId,
    /**
     * 알림 메타정보. 큰 첨부(이미지/파일)는 외부 URL 로 참조해야 한다 — 본 컬럼은
     * 인덱스/조회 부하 회피를 위해 10KB 로 제한.
     */
    @Size(max = 10_000) String payload,
    /**
     * 1~20 범위. 너무 큰 값은 backoff 시퀀스의 마지막 값(예: 6h)이 무한 반복되며
     * 외부 시스템에 과도한 부하 → 상한 강제.
     */
    @Min(1) @Max(20) Integer maxAttempts,
    LocalDateTime scheduledAt
) {
}
