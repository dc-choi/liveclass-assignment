package com.liveclassassignment.notification.application.dto;

import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationChannel;
import com.liveclassassignment.notification.domain.NotificationStatus;
import com.liveclassassignment.notification.domain.NotificationType;
import java.time.LocalDateTime;

public record NotificationResponse(
    Long id,
    String dedupKey,
    Long recipientId,
    Long requestedBy,
    NotificationType type,
    NotificationChannel channel,
    String referenceType,
    Long referenceId,
    NotificationStatus status,
    int attemptCount,
    int maxAttempts,
    LocalDateTime nextAttemptAt,
    LocalDateTime scheduledAt,
    LocalDateTime sentAt,
    LocalDateTime readAt,
    String lastError,
    Long restoredBy,
    LocalDateTime restoredAt,
    int restoreCount,
    LocalDateTime createdAt,
    LocalDateTime updatedAt
) {
    public static NotificationResponse from(Notification n) {
        return new NotificationResponse(
            n.getId(),
            n.getDedupKey(),
            n.getRecipientId(),
            n.getRequestedBy(),
            n.getType(),
            n.getChannel(),
            n.getReferenceType(),
            n.getReferenceId(),
            n.getStatus(),
            n.getAttemptCount(),
            n.getMaxAttempts(),
            n.getNextAttemptAt(),
            n.getScheduledAt(),
            n.getSentAt(),
            n.getReadAt(),
            n.getLastError(),
            n.getRestoredBy(),
            n.getRestoredAt(),
            n.getRestoreCount(),
            n.getCreatedAt(),
            n.getUpdatedAt()
        );
    }
}
