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
import com.liveclassassignment.notification.infrastructure.sender.SenderFailureException;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Mock RetryPolicy 가 아닌 실제 ExponentialBackoffRetryPolicy 를 사용한 통합
 * 검증. 일반 NotificationDispatcherTest 는 빠른 다중 dispatch 시나리오를 위해
 * RetryPolicy 를 mock 으로 우회하지만, 그 결과 정책 변경이 dispatcher 와
 * 통합되었을 때의 동작은 검증되지 않는다 — 본 테스트가 그 갭을 메운다.
 */
@SpringBootTest
@TestPropertySource(properties = {
    "notification.retry.max-attempts=5",
    "notification.retry.backoff-seconds=60,300,900,3600,21600"
})
class NotificationDispatcherRealRetryPolicyTest {

    @Autowired NotificationDispatcher dispatcher;
    @Autowired NotificationRepository repository;
    @Autowired EntityManager em;
    @Autowired PlatformTransactionManager txManager;
    @MockitoBean EmailSender emailSender;

    @BeforeEach
    void setup() {
        given(emailSender.channel()).willReturn(NotificationChannel.EMAIL);
    }

    @AfterEach
    void cleanup() {
        repository.deleteAll();
    }

    private Notification persistPending() {
        Notification n = Notification.newPending(
            42L, 7L, NotificationType.ENROLLMENT_COMPLETED, NotificationChannel.EMAIL,
            null, null, "real-policy-" + System.nanoTime(), null, 5, null,
            LocalDateTime.now().minusSeconds(1)
        );
        return repository.saveAndFlush(n);
    }

    /**
     * 실제 백오프(60s+) 가 nextAttemptAt 을 미래로 만들면 폴링 게이트에 막혀
     * 다음 dispatch 가 SKIPPED. 테스트 실행 시간을 줄이기 위해 강제로 과거로 되돌림.
     */
    private void forceNextAttemptAtPast(Long id) {
        new TransactionTemplate(txManager).executeWithoutResult(s ->
            em.createQuery("UPDATE Notification n SET n.nextAttemptAt = :ts WHERE n.id = :id")
                .setParameter("ts", LocalDateTime.now().minusSeconds(1))
                .setParameter("id", id)
                .executeUpdate()
        );
    }

    @Test
    @DisplayName("첫 실패 → nextAttemptAt 이 실제 backoff[0] = 60s 미래")
    void first_failure_uses_first_backoff() {
        Notification n = persistPending();
        Mockito.doThrow(new SenderFailureException("transient")).when(emailSender).send(any());

        LocalDateTime before = LocalDateTime.now();
        DispatchResult result = dispatcher.dispatch(n.getId());
        LocalDateTime after = LocalDateTime.now();

        assertThat(result).isEqualTo(DispatchResult.RETRYING);
        Notification reloaded = repository.findById(n.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.PENDING);
        assertThat(reloaded.getAttemptCount()).isEqualTo(1);
        // 60s ± 테스트 실행 시간 윈도우
        assertThat(reloaded.getNextAttemptAt())
            .isAfterOrEqualTo(before.plusSeconds(60))
            .isBeforeOrEqualTo(after.plusSeconds(60));
    }

    @Test
    @DisplayName("재시도 한도 도달 시 DEAD_LETTER 로 전이 (실제 정책 + 5회)")
    void exhausts_to_dead_letter_via_real_policy() {
        Notification n = persistPending();
        Mockito.doThrow(new SenderFailureException("permanent")).when(emailSender).send(any());

        for (int i = 0; i < 5; i++) {
            forceNextAttemptAtPast(n.getId());
            dispatcher.dispatch(n.getId());
        }

        Notification reloaded = repository.findById(n.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.DEAD_LETTER);
        assertThat(reloaded.getAttemptCount()).isEqualTo(5);
    }
}
