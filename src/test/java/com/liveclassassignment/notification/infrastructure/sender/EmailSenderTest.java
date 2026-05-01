package com.liveclassassignment.notification.infrastructure.sender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationChannel;
import com.liveclassassignment.notification.domain.NotificationType;
import java.time.LocalDateTime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class EmailSenderTest {

    private Notification sample() {
        return Notification.newPending(
            42L, 7L, NotificationType.ENROLLMENT_COMPLETED, NotificationChannel.EMAIL,
            null, null, "k-1", null, 5, null, LocalDateTime.now()
        );
    }

    @Test
    @DisplayName("failureRate=0 — 항상 성공 (확률 비교가 false 로 short-circuit)")
    void zero_failure_rate_always_succeeds() {
        EmailSender sender = new EmailSender(0.0);

        for (int i = 0; i < 100; i++) {
            sender.send(sample());
        }

        assertThat(sender.channel()).isEqualTo(NotificationChannel.EMAIL);
    }

    @Test
    @DisplayName("failureRate=1 — 항상 실패 SenderFailureException")
    void full_failure_rate_always_throws() {
        EmailSender sender = new EmailSender(1.0);

        // ThreadLocalRandom.nextDouble() 의 출력은 [0, 1) 균일분포라
        // 'nextDouble() < 1.0' 은 항상 true → 매번 실패
        for (int i = 0; i < 100; i++) {
            assertThatThrownBy(() -> sender.send(sample()))
                .isInstanceOf(SenderFailureException.class)
                .hasMessageContaining("simulated");
        }
    }

    @Test
    @DisplayName("범위 밖 failureRate — 생성자에서 IllegalArgumentException")
    void invalid_failure_rate() {
        assertThatThrownBy(() -> new EmailSender(-0.1))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EmailSender(1.1))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
