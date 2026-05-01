package com.liveclassassignment.notification.application;

import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationRepository;
import com.liveclassassignment.notification.infrastructure.WorkerIdentity;
import com.liveclassassignment.notification.infrastructure.sender.SenderRegistry;
import java.time.Clock;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class NotificationDispatcher {

    private static final Logger log = LoggerFactory.getLogger(NotificationDispatcher.class);

    private final NotificationRepository repository;
    private final NotificationLocker locker;
    private final NotificationFinalizer finalizer;
    private final SenderRegistry senderRegistry;
    private final WorkerIdentity workerIdentity;
    private final NotificationProperties properties;
    private final Clock clock;

    /**
     * 단일 알림 발송 시도.
     *
     * 트랜잭션 경계:
     *   1) 락 획득 — 짧은 트랜잭션 (CAS UPDATE)
     *   2) Sender.send() — 트랜잭션 외부 (외부 I/O가 트랜잭션을 길게 잡는 것 방지)
     *   3) 결과 반영 — 짧은 트랜잭션 (markSent / markFailed)
     *
     * 결과는 DispatchResult로 반환하며, 어떤 실패든 호출자(워커 루프)는 throw로
     * 받지 않는다. 워커가 다음 알림으로 넘어갈 수 있어야 하기 때문.
     */
    public DispatchResult dispatch(Long notificationId) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDateTime lockUntil = now.plusSeconds(properties.worker().lockTtlSeconds());
        String workerId = workerIdentity.value();

        if (!locker.tryAcquire(notificationId, workerId, lockUntil, now)) {
            return DispatchResult.SKIPPED;
        }

        Notification locked = repository.findById(notificationId)
            .orElseThrow(() -> new IllegalStateException("locked notification not found: " + notificationId));

        Throwable failure = null;
        try {
            senderRegistry.get(locked.getChannel()).send(locked);
        } catch (Throwable t) {
            failure = t;
        }

        if (failure == null) {
            return finalizer.finalizeSuccess(notificationId, LocalDateTime.now(clock));
        }

        String reason = failure.getClass().getSimpleName()
            + (failure.getMessage() != null ? ": " + failure.getMessage() : "");
        log.warn("notification {} send failed (attempt {} of {}): {}",
            notificationId, locked.getAttemptCount() + 1, locked.getMaxAttempts(), reason);
        return finalizer.finalizeFailure(notificationId, reason, LocalDateTime.now(clock));
    }
}
