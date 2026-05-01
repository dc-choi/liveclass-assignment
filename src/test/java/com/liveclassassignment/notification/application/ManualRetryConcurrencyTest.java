package com.liveclassassignment.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationChannel;
import com.liveclassassignment.notification.domain.NotificationRepository;
import com.liveclassassignment.notification.domain.NotificationStateException;
import com.liveclassassignment.notification.domain.NotificationStatus;
import com.liveclassassignment.notification.domain.NotificationType;
import java.time.LocalDateTime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * 운영자 두 명 이상이 동시에 같은 DEAD_LETTER 알림에 retry 호출하는 시나리오.
 *
 * 이전 dirty checking + @Version 방식은 동시 호출 시 한 트랜잭션이
 * OptimisticLockException → 500 응답을 받는 결함이 있었다. M22 의 CAS UPDATE
 * 패턴(retryFromDeadLetterCas)으로 해소한 것을 검증.
 */
@SpringBootTest
class ManualRetryConcurrencyTest {

    @Autowired NotificationCommandService service;
    @Autowired NotificationRepository repository;

    @AfterEach
    void cleanup() {
        repository.deleteAll();
    }

    private Notification persistDeadLetter(String dedupKey) {
        Notification n = Notification.newPending(
            42L, 7L, NotificationType.ENROLLMENT_COMPLETED, NotificationChannel.EMAIL,
            null, null, dedupKey, null, 5, null, LocalDateTime.now()
        );
        // 5번 실패 → DEAD_LETTER
        for (int i = 0; i < 5; i++) {
            n.markProcessing("worker-" + i, LocalDateTime.now().plusMinutes(5));
            n.markFailed("permanent error " + i, LocalDateTime.now().plusMinutes(1));
        }
        return repository.saveAndFlush(n);
    }

    @Test
    @DisplayName("동시 retry 5스레드 — 모두 정상 응답, restoreCount 정확히 1")
    void concurrent_manual_retry_idempotent() throws Exception {
        Notification dead = persistDeadLetter("concurrent-retry");
        assertThat(dead.getStatus()).isEqualTo(NotificationStatus.DEAD_LETTER);

        int concurrency = 5;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(concurrency);
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();

        for (int i = 0; i < concurrency; i++) {
            final long adminId = 9000 + i;
            pool.submit(() -> {
                try {
                    start.await();
                    service.manualRetry(dead.getId(), adminId);
                    ok.incrementAndGet();
                } catch (Throwable t) {
                    errors.incrementAndGet();
                    t.printStackTrace();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        boolean finished = done.await(10, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(finished).as("all tasks finished").isTrue();
        assertThat(errors.get()).as("no OptimisticLockException or other errors").isZero();
        assertThat(ok.get()).isEqualTo(concurrency);

        // 정확히 한 운영자만 부활 시킨 것으로 카운트
        Notification reloaded = repository.findById(dead.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.PENDING);
        assertThat(reloaded.getAttemptCount()).isZero();
        assertThat(reloaded.getRestoreCount()).isEqualTo(1);
        // restoredBy 는 9000~9004 중 하나 (CAS 경합에서 이긴 운영자)
        assertThat(reloaded.getRestoredBy()).isBetween(9000L, 9000L + concurrency - 1);
    }

    @Test
    @DisplayName("이미 부활된 PENDING 자원에 retry 재호출 — 멱등 응답 (restoreCount 변경 없음)")
    void second_retry_on_pending_is_idempotent() {
        Notification dead = persistDeadLetter("two-retries");

        // 첫 번째 부활 성공
        service.manualRetry(dead.getId(), 9001L);
        Notification afterFirst = repository.findById(dead.getId()).orElseThrow();
        assertThat(afterFirst.getStatus()).isEqualTo(NotificationStatus.PENDING);
        assertThat(afterFirst.getRestoreCount()).isEqualTo(1);

        // 두 번째 호출도 200 (멱등) — 이미 PENDING 이라 CAS 영향 0, restoreCount 변경 없음
        service.manualRetry(dead.getId(), 9002L);

        Notification reloaded = repository.findById(dead.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.PENDING);
        assertThat(reloaded.getRestoreCount()).isEqualTo(1);
        assertThat(reloaded.getRestoredBy()).isEqualTo(9001L);  // 첫 운영자 보존
    }

    @Test
    @DisplayName("SENT 상태에 retry 호출 — 409 INVALID_STATE (잘못된 호출)")
    void retry_on_sent_throws_state() {
        Notification dead = persistDeadLetter("then-sent");
        // DEAD_LETTER 를 직접 SENT 로 만들 수는 없으므로, 별도 SENT 알림 생성
        Notification n = Notification.newPending(
            42L, 7L, NotificationType.ENROLLMENT_COMPLETED, NotificationChannel.EMAIL,
            null, null, "sent-already", null, 5, null, LocalDateTime.now()
        );
        n.markProcessing("worker-1", LocalDateTime.now().plusMinutes(5));
        n.markSent(LocalDateTime.now());
        Notification persisted = repository.saveAndFlush(n);
        assertThat(persisted.getStatus()).isEqualTo(NotificationStatus.SENT);

        assertThatThrownBy(() -> service.manualRetry(persisted.getId(), 9001L))
            .isInstanceOf(NotificationStateException.class)
            .hasMessageContaining("manual retry allowed only from DEAD_LETTER");

        // 상태 변경 없음
        Notification reloaded = repository.findById(persisted.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.SENT);
        assertThat(reloaded.getRestoreCount()).isZero();
    }
}
