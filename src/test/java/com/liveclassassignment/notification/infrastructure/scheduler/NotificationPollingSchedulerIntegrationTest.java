package com.liveclassassignment.notification.infrastructure.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationChannel;
import com.liveclassassignment.notification.domain.NotificationRepository;
import com.liveclassassignment.notification.domain.NotificationStatus;
import com.liveclassassignment.notification.domain.NotificationType;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

@SpringBootTest
@TestPropertySource(properties = {
    "notification.worker.enabled=true",
    "notification.worker.poll-interval-ms=50",
    "notification.worker.batch-size=10",
    "notification.retry.backoff-seconds=1,1,1,1,1"
})
class NotificationPollingSchedulerIntegrationTest {

    @Autowired NotificationRepository repository;

    @AfterEach
    void cleanup() {
        repository.deleteAll();
    }

    private Notification persistPending(String dedupKey, NotificationChannel ch) {
        Notification n = Notification.newPending(
            42L,
            7L,
            NotificationType.ENROLLMENT_COMPLETED,
            ch,
            null, null,
            dedupKey,
            null,
            5,
            null,
            LocalDateTime.now().minusSeconds(1)
        );
        return repository.saveAndFlush(n);
    }

    @Test
    @DisplayName("등록한 알림이 폴링 워커에 의해 자동으로 SENT로 전이된다")
    void polling_worker_dispatches_pending_notifications() {
        Notification email = persistPending("k-email", NotificationChannel.EMAIL);
        Notification inApp = persistPending("k-inapp", NotificationChannel.IN_APP);

        await().atMost(Duration.ofSeconds(10))
            .pollInterval(Duration.ofMillis(50))
            .untilAsserted(() -> {
                Notification e = repository.findById(email.getId()).orElseThrow();
                Notification i = repository.findById(inApp.getId()).orElseThrow();
                assertThat(e.getStatus()).isEqualTo(NotificationStatus.SENT);
                assertThat(i.getStatus()).isEqualTo(NotificationStatus.SENT);
            });
    }

    @Test
    @DisplayName("여러 알림 동시 등록 — 모두 SENT 도달")
    void multiple_notifications_all_sent() {
        List<Notification> ns = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            ns.add(persistPending("multi-" + i, i % 2 == 0 ? NotificationChannel.EMAIL : NotificationChannel.IN_APP));
        }

        await().atMost(Duration.ofSeconds(15))
            .pollInterval(Duration.ofMillis(75))
            .untilAsserted(() -> {
                long sent = ns.stream()
                    .map(n -> repository.findById(n.getId()).orElseThrow())
                    .filter(n -> n.getStatus() == NotificationStatus.SENT)
                    .count();
                assertThat(sent).isEqualTo(ns.size());
            });
    }

    @Test
    @DisplayName("scheduled_at 미래 — 시각 도래 전에는 폴링 워커가 픽업하지 않는다")
    void future_scheduled_not_picked_up() throws Exception {
        Notification future = Notification.newPending(
            42L,
            7L,
            NotificationType.CLASS_D1,
            NotificationChannel.IN_APP,
            null, null,
            "future-1",
            null,
            5,
            LocalDateTime.now().plusHours(1),  // 1시간 뒤
            LocalDateTime.now()
        );
        Notification saved = repository.saveAndFlush(future);

        // 충분히 폴링이 돌 시간을 준 뒤에도 PENDING이어야 함
        Thread.sleep(700);

        Notification reloaded = repository.findById(saved.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.PENDING);
        assertThat(reloaded.getAttemptCount()).isZero();
    }
}
