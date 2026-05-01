package com.liveclassassignment.notification.application;

import java.time.LocalDateTime;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class ExponentialBackoffRetryPolicy implements RetryPolicy {

    private final List<Long> backoffSeconds;

    public ExponentialBackoffRetryPolicy(NotificationProperties properties) {
        this.backoffSeconds = List.copyOf(properties.retry().backoffSeconds());
    }

    @Override
    public LocalDateTime nextAttemptAt(int attemptCount, LocalDateTime now) {
        if (attemptCount < 1) {
            throw new IllegalArgumentException("attemptCount must be >= 1: " + attemptCount);
        }
        // attemptCount=1 → backoffSeconds[0], 초과 인덱스는 마지막 값으로 클램프
        int index = Math.min(attemptCount - 1, backoffSeconds.size() - 1);
        return now.plusSeconds(backoffSeconds.get(index));
    }
}
