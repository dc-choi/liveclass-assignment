package com.liveclassassignment.notification.application;

import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationRepository;
import com.liveclassassignment.notification.domain.NotificationStatus;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
public class NotificationFinalizer {

    private final NotificationRepository repository;
    private final RetryPolicy retryPolicy;

    @Transactional
    public DispatchResult finalizeSuccess(Long id, LocalDateTime now) {
        Notification n = repository.findById(id)
            .orElseThrow(() -> new IllegalStateException("notification disappeared: " + id));
        n.markSent(now);
        return DispatchResult.SENT;
    }

    @Transactional
    public DispatchResult finalizeFailure(Long id, String error, LocalDateTime now) {
        Notification n = repository.findById(id)
            .orElseThrow(() -> new IllegalStateException("notification disappeared: " + id));

        int nextAttemptCount = n.getAttemptCount() + 1;
        LocalDateTime nextAttemptAt = nextAttemptCount < n.getMaxAttempts()
            ? retryPolicy.nextAttemptAt(nextAttemptCount, now)
            : null;

        n.markFailed(error, nextAttemptAt);
        return n.getStatus() == NotificationStatus.DEAD_LETTER
            ? DispatchResult.DEAD_LETTERED
            : DispatchResult.RETRYING;
    }
}
