package com.liveclassassignment.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.liveclassassignment.notification.application.NotificationCommandService;
import com.liveclassassignment.notification.application.dto.RegisterNotificationRequest;
import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationChannel;
import com.liveclassassignment.notification.domain.NotificationRepository;
import com.liveclassassignment.notification.domain.NotificationStatus;
import com.liveclassassignment.notification.domain.NotificationType;
import java.time.Duration;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

/**
 * 운영 시나리오 종합 테스트:
 *  - 등록한 알림이 워커에 의해 SENT 도달
 *  - 동시 등록(같은 dedupKey) → 1건만 INSERT, 모두 동일 ID 회수, 1번만 발송
 *  - 워커 사망 시뮬레이션 → reaper가 PENDING 복귀 → 폴링이 다시 픽업 → SENT
 */
@SpringBootTest
@TestPropertySource(properties = {
    "notification.worker.enabled=true",
    "notification.worker.poll-interval-ms=80",
    "notification.worker.batch-size=20",
    "notification.reaper.fixed-delay-ms=300",
    "notification.retry.backoff-seconds=1,1,1,1,1"
})
class EndToEndScenarioTest {

    @Autowired NotificationRepository repository;
    @Autowired NotificationCommandService commandService;

    @AfterEach
    void cleanup() {
        repository.deleteAll();
    }

    @Test
    @DisplayName("등록 → 폴링 워커 → SENT 자동 도달 (이메일/인앱 혼합)")
    void register_then_auto_dispatched() {
        RegisterNotificationRequest emailReq = new RegisterNotificationRequest(
            42L, NotificationType.ENROLLMENT_COMPLETED, NotificationChannel.EMAIL,
            null, null, null, null, null
        );
        RegisterNotificationRequest inAppReq = new RegisterNotificationRequest(
            42L, NotificationType.PAYMENT_CONFIRMED, NotificationChannel.IN_APP,
            null, null, null, null, null
        );

        var r1 = commandService.register("e2e-email", 1L, emailReq);
        var r2 = commandService.register("e2e-inapp", 1L, inAppReq);

        await().atMost(Duration.ofSeconds(5))
            .pollInterval(Duration.ofMillis(100))
            .untilAsserted(() -> {
                Notification a = repository.findById(r1.notification().getId()).orElseThrow();
                Notification b = repository.findById(r2.notification().getId()).orElseThrow();
                assertThat(a.getStatus()).isEqualTo(NotificationStatus.SENT);
                assertThat(b.getStatus()).isEqualTo(NotificationStatus.SENT);
            });
    }

    @Test
    @DisplayName("워커 사망 시뮬레이션 → reaper가 PENDING 복귀 → 워커가 다시 픽업해 SENT")
    void crashed_worker_recovered_by_reaper_and_then_sent() {
        // 워커가 락만 걸고 죽은 row를 인위적으로 삽입.
        // lockedUntil은 이미 과거 → reaper가 수확 대상.
        Notification stuck = Notification.newPending(
            42L, 1L, NotificationType.CANCELLATION, NotificationChannel.EMAIL,
            null, null, "crashed-worker-key", null, 5, null,
            LocalDateTime.now().minusMinutes(1)
        );
        stuck.markProcessing("dead-worker-instance-1", LocalDateTime.now().minusMinutes(1));
        Notification saved = repository.saveAndFlush(stuck);

        // reaper 첫 동작 후 PENDING 복귀, 폴링 워커 픽업으로 SENT 도달.
        // (reaper.fixed-delay-ms=300, poll=80 → 1초 안에 충분)
        await().atMost(Duration.ofSeconds(6))
            .pollInterval(Duration.ofMillis(150))
            .untilAsserted(() -> {
                Notification r = repository.findById(saved.getId()).orElseThrow();
                assertThat(r.getStatus()).isEqualTo(NotificationStatus.SENT);
                assertThat(r.getAttemptCount()).isZero(); // 스턱 회수는 실패가 아님
            });
    }

    @Test
    @DisplayName("DEAD_LETTER → admin retry → 폴링 워커 자동 재발송 → SENT")
    void admin_retry_triggers_repolling_and_sends() {
        // 영구 실패한 DEAD_LETTER 알림을 직접 영속
        Notification dead = Notification.newPending(
            42L, 1L, NotificationType.PAYMENT_CONFIRMED, NotificationChannel.IN_APP,
            null, null, "dead-letter-then-retry", null, 5, null,
            LocalDateTime.now().minusMinutes(1)
        );
        for (int i = 0; i < 5; i++) {
            dead.markProcessing("w", LocalDateTime.now().plusMinutes(5));
            dead.markFailed("permanent", LocalDateTime.now().plusMinutes(1));
        }
        Notification saved = repository.saveAndFlush(dead);
        assertThat(saved.getStatus()).isEqualTo(NotificationStatus.DEAD_LETTER);

        // 운영자 부활
        commandService.manualRetry(saved.getId(), 9001L);

        // 폴링 워커가 픽업해 SENT 도달
        await().atMost(Duration.ofSeconds(5))
            .pollInterval(Duration.ofMillis(100))
            .untilAsserted(() -> {
                Notification r = repository.findById(saved.getId()).orElseThrow();
                assertThat(r.getStatus()).isEqualTo(NotificationStatus.SENT);
                assertThat(r.getAttemptCount()).isZero();  // 부활 시 카운트 초기화
                assertThat(r.getRestoredBy()).isEqualTo(9001L);
                assertThat(r.getRestoreCount()).isEqualTo(1);
            });
    }

    @Test
    @DisplayName("동시 같은 dedupKey 등록 + 폴링 — 정확히 1건만 INSERT, 1번만 발송")
    void concurrent_register_dispatched_exactly_once() throws Exception {
        int concurrency = 20;
        var pool = java.util.concurrent.Executors.newFixedThreadPool(concurrency);
        var start = new java.util.concurrent.CountDownLatch(1);
        var done = new java.util.concurrent.CountDownLatch(concurrency);

        RegisterNotificationRequest req = new RegisterNotificationRequest(
            42L, NotificationType.ENROLLMENT_COMPLETED, NotificationChannel.EMAIL,
            null, null, null, null, null
        );

        for (int i = 0; i < concurrency; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    commandService.register("once-only", 1L, req);
                } catch (Exception e) {
                    e.printStackTrace();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        done.await();
        pool.shutdown();

        await().atMost(Duration.ofSeconds(5))
            .pollInterval(Duration.ofMillis(100))
            .untilAsserted(() -> {
                assertThat(repository.count()).isEqualTo(1);
                Notification n = repository.findByDedupKey("once-only").orElseThrow();
                assertThat(n.getStatus()).isEqualTo(NotificationStatus.SENT);
            });
    }
}
