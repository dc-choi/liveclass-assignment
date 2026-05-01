package com.liveclassassignment.notification.application.dto;

import com.liveclassassignment.notification.domain.NotificationChannel;
import com.liveclassassignment.notification.domain.NotificationType;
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
    @Min(1) Integer maxAttempts,
    LocalDateTime scheduledAt
) {
}
