package com.liveclassassignment.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ExponentialBackoffRetryPolicyTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 5, 1, 10, 0);

    private ExponentialBackoffRetryPolicy policy(List<Long> seconds) {
        NotificationProperties props = new NotificationProperties(
            new NotificationProperties.Retry(seconds.size(), seconds),
            new NotificationProperties.Worker(false, 1000, 20, 300),
            new NotificationProperties.Reaper(60000)
        );
        return new ExponentialBackoffRetryPolicy(props);
    }

    @Test
    @DisplayName("attemptCount 1..N — 정의된 backoff 사용")
    void uses_defined_backoff() {
        ExponentialBackoffRetryPolicy p = policy(List.of(60L, 300L, 900L, 3600L, 21600L));

        assertThat(p.nextAttemptAt(1, NOW)).isEqualTo(NOW.plusSeconds(60));
        assertThat(p.nextAttemptAt(2, NOW)).isEqualTo(NOW.plusSeconds(300));
        assertThat(p.nextAttemptAt(3, NOW)).isEqualTo(NOW.plusSeconds(900));
        assertThat(p.nextAttemptAt(4, NOW)).isEqualTo(NOW.plusSeconds(3600));
        assertThat(p.nextAttemptAt(5, NOW)).isEqualTo(NOW.plusSeconds(21600));
    }

    @Test
    @DisplayName("attemptCount 가 backoff 길이 초과 시 마지막 값 유지(클램프)")
    void clamps_to_last_value() {
        ExponentialBackoffRetryPolicy p = policy(List.of(60L, 300L));

        assertThat(p.nextAttemptAt(3, NOW)).isEqualTo(NOW.plusSeconds(300));
        assertThat(p.nextAttemptAt(100, NOW)).isEqualTo(NOW.plusSeconds(300));
    }

    @Test
    @DisplayName("attemptCount < 1 — IllegalArgumentException")
    void rejects_invalid_attempt_count() {
        ExponentialBackoffRetryPolicy p = policy(List.of(60L));

        assertThatThrownBy(() -> p.nextAttemptAt(0, NOW))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
