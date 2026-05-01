package com.liveclassassignment.notification.application;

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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Finalizer 의 CAS UPDATE 가 lockedBy 불일치 시 LOST_LOCK 으로 응답하는지 검증.
 * lockTtl 만료 후 reaper 가 PENDING 으로 회수하거나 다른 워커가 락을 가져간 경우
 * 우리 워커의 SENT/FAILED 마킹이 "잘못된 상태에 commit" 되는 것을 막는 게 목적.
 */
@SpringBootTest
class NotificationFinalizerCasTest {

    @Autowired NotificationFinalizer finalizer;
    @Autowired NotificationRepository repository;
    @Autowired PlatformTransactionManager txManager;

    @AfterEach
    void cleanup() {
        repository.deleteAll();
    }

    private Notification persistProcessing(String workerId) {
        Notification n = Notification.newPending(
            42L, 7L, NotificationType.ENROLLMENT_COMPLETED, NotificationChannel.EMAIL,
            null, null, "fin-" + System.nanoTime(), null, 5, null,
            LocalDateTime.now().minusSeconds(1)
        );
        n.markProcessing(workerId, LocalDateTime.now().plusMinutes(5));
        return repository.saveAndFlush(n);
    }

    @Test
    @DisplayName("finalizeSuccess — lockedBy 일치 시 SENT 마킹")
    void success_with_matching_worker() {
        Notification n = persistProcessing("worker-A");

        DispatchResult result = finalizer.finalizeSuccess(n.getId(), "worker-A", LocalDateTime.now());

        assertThat(result).isEqualTo(DispatchResult.SENT);
        Notification reloaded = repository.findById(n.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.SENT);
        assertThat(reloaded.getLockedBy()).isNull();
    }

    @Test
    @DisplayName("finalizeSuccess — 다른 워커가 락 보유 중이면 LOST_LOCK, 상태 변경 없음")
    void success_with_different_worker_loses_lock() {
        Notification n = persistProcessing("worker-A");

        DispatchResult result = finalizer.finalizeSuccess(n.getId(), "worker-B", LocalDateTime.now());

        assertThat(result).isEqualTo(DispatchResult.LOST_LOCK);
        Notification reloaded = repository.findById(n.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.PROCESSING);
        assertThat(reloaded.getLockedBy()).isEqualTo("worker-A");
    }

    @Test
    @DisplayName("finalizeSuccess — Reaper 가 회수해 PENDING 인 row 에 commit 시도 → LOST_LOCK")
    void success_after_reaper_recovery_loses_lock() {
        Notification n = persistProcessing("worker-A");
        // reaper 시뮬레이션: PENDING 으로 강제 복귀 (별도 commit 트랜잭션)
        new TransactionTemplate(txManager).executeWithoutResult(s ->
            repository.recoverStuckBefore(LocalDateTime.now().plusYears(1))
        );

        DispatchResult result = finalizer.finalizeSuccess(n.getId(), "worker-A", LocalDateTime.now());

        assertThat(result).isEqualTo(DispatchResult.LOST_LOCK);
        Notification reloaded = repository.findById(n.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.PENDING);
    }

    @Test
    @DisplayName("finalizeFailure — lockedBy 일치 시 PENDING + attemptCount++")
    void failure_retries_with_matching_worker() {
        Notification n = persistProcessing("worker-A");
        int before = n.getAttemptCount();

        DispatchResult result = finalizer.finalizeFailure(
            n.getId(), "worker-A", "smtp 502", before, 5, LocalDateTime.now()
        );

        assertThat(result).isEqualTo(DispatchResult.RETRYING);
        Notification reloaded = repository.findById(n.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.PENDING);
        assertThat(reloaded.getAttemptCount()).isEqualTo(before + 1);
        assertThat(reloaded.getLastError()).isEqualTo("smtp 502");
    }

    @Test
    @DisplayName("finalizeFailure — maxAttempts 도달 시 DEAD_LETTER")
    void failure_exhausts_to_dead_letter() {
        Notification n = persistProcessing("worker-A");

        DispatchResult result = finalizer.finalizeFailure(
            n.getId(), "worker-A", "permanent", 4, 5, LocalDateTime.now()
        );

        assertThat(result).isEqualTo(DispatchResult.DEAD_LETTERED);
        Notification reloaded = repository.findById(n.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.DEAD_LETTER);
    }

    @Test
    @DisplayName("finalizePermanentFailure — 즉시 DEAD_LETTER, attemptCount + 1")
    void permanent_failure_immediately_dead_letters() {
        Notification n = persistProcessing("worker-A");
        int before = n.getAttemptCount();

        DispatchResult result = finalizer.finalizePermanentFailure(
            n.getId(), "worker-A", "smtp 4xx invalid recipient"
        );

        assertThat(result).isEqualTo(DispatchResult.DEAD_LETTERED);
        Notification reloaded = repository.findById(n.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.DEAD_LETTER);
        assertThat(reloaded.getAttemptCount()).isEqualTo(before + 1);
        assertThat(reloaded.getLastError()).contains("invalid recipient");
    }
}
