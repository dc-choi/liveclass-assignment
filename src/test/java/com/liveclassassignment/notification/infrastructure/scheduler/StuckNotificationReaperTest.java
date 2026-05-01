package com.liveclassassignment.notification.infrastructure.scheduler;

import static org.assertj.core.api.Assertions.assertThat;

import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationChannel;
import com.liveclassassignment.notification.domain.NotificationRepository;
import com.liveclassassignment.notification.domain.NotificationStatus;
import com.liveclassassignment.notification.domain.NotificationType;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@TestPropertySource(properties = {
    "notification.worker.enabled=true",
    "notification.worker.poll-interval-ms=999999",
    "notification.reaper.fixed-delay-ms=999999"
})
class StuckNotificationReaperTest {

    @Autowired StuckNotificationReaper reaper;
    @Autowired NotificationRepository repository;

    @AfterEach
    void cleanup() {
        repository.deleteAll();
    }

    private Notification persistStuck(LocalDateTime lockedUntil) {
        Notification n = Notification.newPending(
            42L,
            7L,
            NotificationType.ENROLLMENT_COMPLETED,
            NotificationChannel.EMAIL,
            null, null,
            "stuck-" + System.nanoTime(),
            null,
            5,
            null,
            LocalDateTime.now().minusSeconds(1)
        );
        n.markProcessing("dead-worker", lockedUntil);
        return repository.saveAndFlush(n);
    }

    @Test
    @DisplayName("PROCESSING + lockedUntil 만료 → PENDING 복귀, 락 해제")
    @Transactional
    void recovers_expired_locks() {
        Notification stuck1 = persistStuck(LocalDateTime.now().minusMinutes(10));
        Notification stuck2 = persistStuck(LocalDateTime.now().minusSeconds(1));

        reaper.recoverStuck();

        Notification r1 = repository.findById(stuck1.getId()).orElseThrow();
        Notification r2 = repository.findById(stuck2.getId()).orElseThrow();
        assertThat(r1.getStatus()).isEqualTo(NotificationStatus.PENDING);
        assertThat(r1.getLockedBy()).isNull();
        assertThat(r1.getLockedUntil()).isNull();
        assertThat(r1.getAttemptCount()).isZero();
        assertThat(r2.getStatus()).isEqualTo(NotificationStatus.PENDING);
    }

    @Test
    @DisplayName("PROCESSING + lockedUntil 미래 → 손대지 않음 (다른 워커가 작업 중)")
    @Transactional
    void leaves_active_locks_alone() {
        Notification active = persistStuck(LocalDateTime.now().plusMinutes(5));

        reaper.recoverStuck();

        Notification r = repository.findById(active.getId()).orElseThrow();
        assertThat(r.getStatus()).isEqualTo(NotificationStatus.PROCESSING);
        assertThat(r.getLockedBy()).isEqualTo("dead-worker");
        assertThat(r.getLockedUntil()).isAfter(LocalDateTime.now());
    }

    @Test
    @DisplayName("SENT/DEAD_LETTER/PENDING 등 비-PROCESSING 상태는 손대지 않음")
    @Transactional
    void leaves_non_processing_alone() {
        Notification pending = Notification.newPending(
            42L, 7L, NotificationType.CLASS_D1, NotificationChannel.IN_APP,
            null, null, "pending-1", null, 5, null, LocalDateTime.now()
        );
        repository.saveAndFlush(pending);

        reaper.recoverStuck();

        Notification r = repository.findById(pending.getId()).orElseThrow();
        assertThat(r.getStatus()).isEqualTo(NotificationStatus.PENDING);
    }
}
