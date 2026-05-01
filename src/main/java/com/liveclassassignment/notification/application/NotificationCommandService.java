package com.liveclassassignment.notification.application;

import com.liveclassassignment.notification.application.dto.RegisterNotificationRequest;
import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationRepository;
import java.time.Clock;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class NotificationCommandService {

    private final NotificationRepository repository;
    private final Clock clock;

    @Value("${notification.retry.max-attempts:5}")
    private int defaultMaxAttempts;

    public RegistrationResult register(String dedupKey, RegisterNotificationRequest req) {
        if (dedupKey == null || dedupKey.isBlank()) {
            throw new IllegalArgumentException("dedupKey required");
        }

        return repository.findByDedupKey(dedupKey)
            .map(RegistrationResult::alreadyExists)
            .orElseGet(() -> insertOrLoseRace(dedupKey, req));
    }

    private RegistrationResult insertOrLoseRace(String dedupKey, RegisterNotificationRequest req) {
        LocalDateTime now = LocalDateTime.now(clock);
        int maxAttempts = req.maxAttempts() != null ? req.maxAttempts() : defaultMaxAttempts;

        Notification candidate = Notification.newPending(
            req.recipientId(),
            req.type(),
            req.channel(),
            req.referenceType(),
            req.referenceId(),
            dedupKey,
            req.payload(),
            maxAttempts,
            req.scheduledAt(),
            now
        );

        try {
            return RegistrationResult.created(repository.saveAndFlush(candidate));
        } catch (DataIntegrityViolationException race) {
            return repository.findByDedupKey(dedupKey)
                .map(RegistrationResult::alreadyExists)
                .orElseThrow(() -> new IllegalStateException(
                    "UNIQUE conflict on dedupKey '" + dedupKey + "' but row not found", race));
        }
    }
}
