package com.liveclassassignment.notification.application.dto;

import com.liveclassassignment.notification.domain.NotificationChannel;
import com.liveclassassignment.notification.domain.NotificationType;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.LocalDateTime;

public record RegisterNotificationRequest(
    @NotNull Long recipientId,
    @NotNull NotificationType type,
    @NotNull NotificationChannel channel,
    String referenceType,
    Long referenceId,
    String payload,
    @Min(1) Integer maxAttempts,
    LocalDateTime scheduledAt
) {
}
