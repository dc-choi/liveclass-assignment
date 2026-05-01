package com.liveclassassignment.notification.application;

import com.liveclassassignment.notification.domain.NotificationRepository;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Sender 호출이 끝난 뒤 결과를 영속화하는 책임.
 *
 * 모든 finalize 메서드는 CAS UPDATE 로 commit 하며, 영향 행 수가 0 이면
 * LOST_LOCK 으로 응답한다. lockTtl 만료 후 reaper 가 PENDING 으로 회수하거나
 * 다른 워커가 락을 가져간 경우, 우리 워커의 markSent 가 잘못된 상태에 commit
 * 되는 것을 막는 게 목적. 이렇게 하면:
 *  - 우리 워커가 외부 발송에 성공했더라도 그 사이 lockTtl 이 지나 reaper 가
 *    회수했다면 SENT 마킹은 실패하고, 다른 워커가 다시 발송할 수 있다 (at-least-once).
 *  - 한 row 에 두 워커가 동시에 finalize 를 시도해도 lockedBy 불일치로 한 워커만
 *    commit 성공.
 */
@Component
@RequiredArgsConstructor
public class NotificationFinalizer {

    private static final Logger log = LoggerFactory.getLogger(NotificationFinalizer.class);
    private static final int LAST_ERROR_MAX_LENGTH = 1000;

    private final NotificationRepository repository;
    private final RetryPolicy retryPolicy;

    @Transactional
    public DispatchResult finalizeSuccess(Long id, String workerId, LocalDateTime now) {
        int updated = repository.markSentCas(id, workerId, now);
        if (updated == 0) {
            log.warn("lost lock on success path: notification {} no longer owned by worker {}",
                id, workerId);
            return DispatchResult.LOST_LOCK;
        }
        return DispatchResult.SENT;
    }

    /**
     * 재시도 가능 실패. 호출자가 currentAttemptCount, maxAttempts 를 함께 전달해
     * Java 레벨에서 retry 여부를 분기한다(SQL 분기는 RDBMS 마다 표현이 다르고
     * 가독성이 낮음).
     */
    @Transactional
    public DispatchResult finalizeFailure(Long id, String workerId, String error,
                                          int currentAttemptCount, int maxAttempts,
                                          LocalDateTime now) {
        int nextAttemptCount = currentAttemptCount + 1;
        String truncated = truncate(error);

        if (nextAttemptCount >= maxAttempts) {
            int updated = repository.markDeadLetterCas(id, workerId, truncated);
            if (updated == 0) {
                log.warn("lost lock on dead-letter path: notification {} no longer owned by worker {}",
                    id, workerId);
                return DispatchResult.LOST_LOCK;
            }
            return DispatchResult.DEAD_LETTERED;
        }

        LocalDateTime nextAttemptAt = retryPolicy.nextAttemptAt(nextAttemptCount, now);
        int updated = repository.markFailedRetryingCas(id, workerId, truncated, nextAttemptAt);
        if (updated == 0) {
            log.warn("lost lock on retry path: notification {} no longer owned by worker {}",
                id, workerId);
            return DispatchResult.LOST_LOCK;
        }
        return DispatchResult.RETRYING;
    }

    /**
     * 영구 실패 — 재시도 한도와 무관하게 즉시 DEAD_LETTER. attemptCount 는 +1.
     * 외부 시스템이 명시적으로 영구 실패를 알린 경우(예: SMTP 4xx 잘못된 수신자)
     * 5번 재시도가 무의미하므로 즉시 분리.
     */
    @Transactional
    public DispatchResult finalizePermanentFailure(Long id, String workerId, String error) {
        int updated = repository.markDeadLetterCas(id, workerId, truncate(error));
        if (updated == 0) {
            log.warn("lost lock on permanent-failure path: notification {} no longer owned by worker {}",
                id, workerId);
            return DispatchResult.LOST_LOCK;
        }
        return DispatchResult.DEAD_LETTERED;
    }

    private static String truncate(String error) {
        if (error == null) return null;
        return error.length() <= LAST_ERROR_MAX_LENGTH
            ? error
            : error.substring(0, LAST_ERROR_MAX_LENGTH);
    }
}
