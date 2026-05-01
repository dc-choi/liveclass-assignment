package com.liveclassassignment.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationChannel;
import com.liveclassassignment.notification.domain.NotificationRepository;
import com.liveclassassignment.notification.domain.NotificationStatus;
import com.liveclassassignment.notification.domain.NotificationType;
import com.liveclassassignment.notification.infrastructure.sender.EmailSender;
import com.liveclassassignment.notification.infrastructure.sender.PermanentSenderFailureException;
import com.liveclassassignment.notification.infrastructure.sender.SenderFailureException;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
class NotificationDispatcherTest {

    @Autowired NotificationDispatcher dispatcher;
    @Autowired NotificationRepository repository;
    @Autowired NotificationLocker locker;

    @MockitoBean EmailSender emailSender;
    @MockitoBean RetryPolicy retryPolicy;

    @BeforeEach
    void setupMocks() {
        given(emailSender.channel()).willReturn(NotificationChannel.EMAIL);
        // 즉시 재시도 가능하도록 nextAttemptAt = now - 1s
        given(retryPolicy.nextAttemptAt(Mockito.anyInt(), any()))
            .willAnswer(inv -> ((LocalDateTime) inv.getArgument(1)).minusSeconds(1));
    }

    @AfterEach
    void cleanup() {
        repository.deleteAll();
    }

    private Notification persistPending(int maxAttempts) {
        Notification n = Notification.newPending(
            42L,
            7L,
            NotificationType.ENROLLMENT_COMPLETED,
            NotificationChannel.EMAIL,
            null, null,
            "k-" + System.nanoTime(),
            null,
            maxAttempts,
            null,
            LocalDateTime.now().minusSeconds(1)
        );
        return repository.saveAndFlush(n);
    }

    @Test
    @DisplayName("첫 시도 성공 → SENT")
    void first_attempt_success() {
        Notification n = persistPending(5);
        // emailSender.send는 default no-op (mock void) → 성공

        DispatchResult result = dispatcher.dispatch(n.getId());

        assertThat(result).isEqualTo(DispatchResult.SENT);
        Notification reloaded = repository.findById(n.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.SENT);
        assertThat(reloaded.getSentAt()).isNotNull();
        assertThat(reloaded.getLockedBy()).isNull();
        assertThat(reloaded.getLockedUntil()).isNull();
    }

    @Test
    @DisplayName("첫 시도 실패 → RETRYING, attemptCount=1, status=PENDING")
    void first_attempt_failure_retries() {
        Notification n = persistPending(5);
        Mockito.doThrow(new SenderFailureException("smtp 502"))
            .when(emailSender).send(any());

        DispatchResult result = dispatcher.dispatch(n.getId());

        assertThat(result).isEqualTo(DispatchResult.RETRYING);
        Notification reloaded = repository.findById(n.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.PENDING);
        assertThat(reloaded.getAttemptCount()).isEqualTo(1);
        assertThat(reloaded.getLastError()).contains("smtp 502");
        assertThat(reloaded.getLockedBy()).isNull();
    }

    @Test
    @DisplayName("N번 실패 후 성공 → 최종 SENT")
    void retries_then_succeeds() {
        Notification n = persistPending(5);
        Mockito.doThrow(new SenderFailureException("first"))
               .doThrow(new SenderFailureException("second"))
               .doNothing()
               .when(emailSender).send(any());

        assertThat(dispatcher.dispatch(n.getId())).isEqualTo(DispatchResult.RETRYING);
        assertThat(dispatcher.dispatch(n.getId())).isEqualTo(DispatchResult.RETRYING);
        assertThat(dispatcher.dispatch(n.getId())).isEqualTo(DispatchResult.SENT);

        Notification reloaded = repository.findById(n.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.SENT);
        assertThat(reloaded.getAttemptCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("max 초과 — DEAD_LETTER 전이, 다음 dispatch는 SKIPPED")
    void exhausts_to_dead_letter() {
        Notification n = persistPending(3);
        Mockito.doThrow(new SenderFailureException("permanent"))
            .when(emailSender).send(any());

        assertThat(dispatcher.dispatch(n.getId())).isEqualTo(DispatchResult.RETRYING);
        assertThat(dispatcher.dispatch(n.getId())).isEqualTo(DispatchResult.RETRYING);
        assertThat(dispatcher.dispatch(n.getId())).isEqualTo(DispatchResult.DEAD_LETTERED);

        Notification reloaded = repository.findById(n.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.DEAD_LETTER);
        assertThat(reloaded.getAttemptCount()).isEqualTo(3);
        assertThat(reloaded.getLastError()).contains("permanent");

        // DEAD_LETTER는 락 획득 불가 → SKIPPED
        assertThat(dispatcher.dispatch(n.getId())).isEqualTo(DispatchResult.SKIPPED);
    }

    @Test
    @DisplayName("PermanentSenderFailureException — 재시도 없이 즉시 DEAD_LETTER, attemptCount=1")
    void permanent_failure_skips_retries() {
        Notification n = persistPending(5);
        Mockito.doThrow(new PermanentSenderFailureException("smtp 550 invalid recipient"))
            .when(emailSender).send(any());

        DispatchResult result = dispatcher.dispatch(n.getId());

        assertThat(result).isEqualTo(DispatchResult.DEAD_LETTERED);
        Notification reloaded = repository.findById(n.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.DEAD_LETTER);
        // 단 한 번만 시도해도 즉시 분리 — 5번 재시도 비용 절약
        assertThat(reloaded.getAttemptCount()).isEqualTo(1);
        assertThat(reloaded.getLastError()).contains("invalid recipient");
        // emailSender.send 는 한 번만 호출
        Mockito.verify(emailSender, Mockito.times(1)).send(any());
    }

    @Test
    @DisplayName("이미 다른 워커가 락을 가진 알림 — SKIPPED (각 단계 별도 트랜잭션)")
    void skipped_when_already_locked() {
        Notification n = persistPending(5);
        // 다른 워커가 먼저 락 획득 — 자체 @Transactional 로 commit 됨
        boolean acquired = locker.tryAcquire(n.getId(), "other-worker",
            LocalDateTime.now().plusMinutes(5), LocalDateTime.now());
        assertThat(acquired).isTrue();

        // 이제 dispatcher 가 시도 → 별도 트랜잭션이라 다른 워커의 락이 보임 → 락 획득 실패
        DispatchResult result = dispatcher.dispatch(n.getId());

        assertThat(result).isEqualTo(DispatchResult.SKIPPED);
        // EmailSender.send 는 호출되지 않아야 함
        Mockito.verify(emailSender, Mockito.never()).send(any());
    }

    @Test
    @DisplayName("두 워커가 동시에 같은 알림 dispatch — 한쪽만 SENT, 다른 쪽 SKIPPED")
    void exactly_one_worker_processes_when_concurrent() throws Exception {
        Notification n = persistPending(5);

        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<DispatchResult> r1 = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<DispatchResult> r2 = new java.util.concurrent.atomic.AtomicReference<>();

        Thread t1 = new Thread(() -> {
            try { start.await(); } catch (InterruptedException e) { return; }
            r1.set(dispatcher.dispatch(n.getId()));
        });
        Thread t2 = new Thread(() -> {
            try { start.await(); } catch (InterruptedException e) { return; }
            r2.set(dispatcher.dispatch(n.getId()));
        });
        t1.start();
        t2.start();
        start.countDown();
        t1.join(5000);
        t2.join(5000);

        DispatchResult a = r1.get();
        DispatchResult b = r2.get();

        // 정확히 한 쪽만 SENT, 다른 쪽은 SKIPPED
        assertThat(a == DispatchResult.SENT ^ b == DispatchResult.SENT).isTrue();
        assertThat(a == DispatchResult.SKIPPED || b == DispatchResult.SKIPPED).isTrue();

        Notification reloaded = repository.findById(n.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.SENT);
        // send는 정확히 한 번만 호출
        Mockito.verify(emailSender, Mockito.times(1)).send(any());
    }
}
