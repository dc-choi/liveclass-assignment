package com.liveclassassignment.notification.application;

import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationRepository;
import com.liveclassassignment.notification.infrastructure.WorkerIdentity;
import com.liveclassassignment.notification.infrastructure.sender.PermanentSenderFailureException;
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
     *   2) Sender.send() — 트랜잭션 외부 (외부 I/O가 트랜잭션을 길게 잡지 않게)
     *   3) 결과 반영 — 짧은 트랜잭션, CAS UPDATE (lockedBy 검증 포함)
     *
     * 결과는 DispatchResult 로 반환하며 어떤 실패든 throw 하지 않는다 — 워커 루프가
     * 다음 알림으로 넘어갈 수 있어야 하기 때문.
     *
     * Sender 가 PermanentSenderFailureException 을 던지면 재시도 없이 즉시
     * DEAD_LETTER 로 전이해 외부 호출 비용 낭비를 막는다.
     */
    public DispatchResult dispatch(Long notificationId) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDateTime lockUntil = now.plusSeconds(properties.worker().lockTtlSeconds());
        String workerId = workerIdentity.value();

        if (!locker.tryAcquire(notificationId, workerId, lockUntil, now)) {
            return DispatchResult.SKIPPED;
        }

        Notification locked = loadLockedOrNull(notificationId, workerId);
        if (locked == null) {
            return DispatchResult.LOST_LOCK;
        }

        Throwable failure = null;
        try {
            senderRegistry.get(locked.getChannel()).send(locked);
        } catch (Throwable t) {
            failure = t;
        }

        LocalDateTime finalizeAt = LocalDateTime.now(clock);
        return failure == null
            ? finalizer.finalizeSuccess(notificationId, workerId, finalizeAt)
            : handleSendFailure(notificationId, workerId, locked, failure, finalizeAt);
    }

    /**
     * 락 획득 후 row 가 사라진 경우(운영 경로 없음, 만일에 대비) LOST_LOCK 반환.
     * lockedBy 는 다른 트랜잭션으로 commit 된 상태라 자가 release 안 되지만 lockTtl
     * 만료 후 reaper 가 회수해 정합성 복구.
     */
    private Notification loadLockedOrNull(Long notificationId, String workerId) {
        Notification locked = repository.findById(notificationId).orElse(null);
        if (locked == null) {
            log.warn("locked notification disappeared: id={} (worker {}). lockTtl 만료 후 reaper 회수.",
                notificationId, workerId);
        }
        return locked;
    }

    private DispatchResult handleSendFailure(Long notificationId, String workerId,
                                              Notification locked, Throwable failure,
                                              LocalDateTime finalizeAt) {
        String reason = failure.getClass().getSimpleName()
            + (failure.getMessage() != null ? ": " + failure.getMessage() : "");

        if (failure instanceof PermanentSenderFailureException permanent) {
            log.warn("notification {} permanent failure (worker {}, type {}): {}",
                notificationId, workerId, permanent.getClass().getSimpleName(), reason);
            return finalizer.finalizePermanentFailure(notificationId, workerId, reason);
        }

        log.warn("notification {} send failed (attempt {} of {}, worker {}): {}",
            notificationId, locked.getAttemptCount() + 1, locked.getMaxAttempts(),
            workerId, reason);
        return finalizer.finalizeFailure(
            notificationId, workerId, reason,
            locked.getAttemptCount(), locked.getMaxAttempts(),
            finalizeAt
        );
    }
}
