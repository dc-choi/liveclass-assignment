package com.liveclassassignment.notification.application;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "notification")
public record NotificationProperties(
    Retry retry,
    Worker worker,
    Reaper reaper
) {
    public record Retry(int maxAttempts, List<Long> backoffSeconds) {
        public Retry {
            if (maxAttempts <= 0) {
                throw new IllegalArgumentException("maxAttempts must be positive: " + maxAttempts);
            }
            if (backoffSeconds == null || backoffSeconds.isEmpty()) {
                throw new IllegalArgumentException("backoffSeconds must be non-empty");
            }
            for (Long s : backoffSeconds) {
                if (s == null || s <= 0) {
                    throw new IllegalArgumentException("backoffSeconds entries must be positive");
                }
            }
            // 외부 List 변경에 영향받지 않도록 immutable copy
            backoffSeconds = List.copyOf(backoffSeconds);
        }
    }

    public record Worker(boolean enabled, long pollIntervalMs, int batchSize, long lockTtlSeconds) {
        public Worker {
            if (pollIntervalMs <= 0) throw new IllegalArgumentException("pollIntervalMs must be positive");
            if (batchSize <= 0) throw new IllegalArgumentException("batchSize must be positive");
            if (lockTtlSeconds <= 0) throw new IllegalArgumentException("lockTtlSeconds must be positive");
        }
    }

    public record Reaper(long fixedDelayMs) {
        public Reaper {
            if (fixedDelayMs <= 0) throw new IllegalArgumentException("fixedDelayMs must be positive");
        }
    }
}
