package com.liveclassassignment.notification.domain;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface NotificationRepository extends JpaRepository<Notification, Long> {

    Optional<Notification> findByDedupKey(String dedupKey);

    Page<Notification> findByRecipientId(Long recipientId, Pageable pageable);

    Page<Notification> findByRecipientIdAndReadAtIsNull(Long recipientId, Pageable pageable);

    Page<Notification> findByRecipientIdAndReadAtIsNotNull(Long recipientId, Pageable pageable);

    /**
     * CAS UPDATE: PENDING + 시각 도래 + 락 만료(or null) 인 알림에만 락 부여.
     * 영향 행 수 1 = 락 획득, 0 = 다른 워커가 가져갔거나 상태가 바뀜.
     * @return 영향 행 수 (0 또는 1)
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE Notification n
        SET n.status = com.liveclassassignment.notification.domain.NotificationStatus.PROCESSING,
            n.lockedBy = :workerId,
            n.lockedUntil = :lockUntil
        WHERE n.id = :id
          AND n.status = com.liveclassassignment.notification.domain.NotificationStatus.PENDING
          AND n.nextAttemptAt <= :now
          AND (n.lockedUntil IS NULL OR n.lockedUntil < :now)
        """)
    int acquireLockCas(@Param("id") Long id,
                       @Param("workerId") String workerId,
                       @Param("lockUntil") LocalDateTime lockUntil,
                       @Param("now") LocalDateTime now);

    /**
     * 폴링 후보: PENDING + 시각 도래 + 락 만료(or null).
     * nextAttemptAt 오름차순 — 시각 도래 빠른 알림부터 처리.
     * 인덱스 (status, next_attempt_at) 를 정렬까지 그대로 활용 (ORDER BY 추가 정렬 비용 0).
     */
    @Query("""
        SELECT n.id
        FROM Notification n
        WHERE n.status = com.liveclassassignment.notification.domain.NotificationStatus.PENDING
          AND n.nextAttemptAt <= :now
          AND (n.lockedUntil IS NULL OR n.lockedUntil < :now)
        ORDER BY n.nextAttemptAt ASC
        """)
    List<Long> findDispatchableIds(@Param("now") LocalDateTime now, Pageable pageable);

    /**
     * SENT 전이 CAS — 락 보유자가 우리 워커일 때만 commit.
     * Reaper 가 회수했거나 다른 워커가 가져간 row 에는 영향 0 → 호출자가 LOST_LOCK 처리.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE Notification n
        SET n.status = com.liveclassassignment.notification.domain.NotificationStatus.SENT,
            n.sentAt = :now,
            n.lockedBy = NULL,
            n.lockedUntil = NULL,
            n.lastError = NULL
        WHERE n.id = :id
          AND n.status = com.liveclassassignment.notification.domain.NotificationStatus.PROCESSING
          AND n.lockedBy = :workerId
        """)
    int markSentCas(@Param("id") Long id,
                    @Param("workerId") String workerId,
                    @Param("now") LocalDateTime now);

    /**
     * 재시도 가능 실패 → PENDING 복귀 CAS. attemptCount + 1, nextAttemptAt 갱신.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE Notification n
        SET n.status = com.liveclassassignment.notification.domain.NotificationStatus.PENDING,
            n.attemptCount = n.attemptCount + 1,
            n.lastError = :error,
            n.nextAttemptAt = :nextAttemptAt,
            n.lockedBy = NULL,
            n.lockedUntil = NULL
        WHERE n.id = :id
          AND n.status = com.liveclassassignment.notification.domain.NotificationStatus.PROCESSING
          AND n.lockedBy = :workerId
        """)
    int markFailedRetryingCas(@Param("id") Long id,
                              @Param("workerId") String workerId,
                              @Param("error") String error,
                              @Param("nextAttemptAt") LocalDateTime nextAttemptAt);

    /**
     * 영구 실패 또는 재시도 한도 초과 → DEAD_LETTER 전이 CAS. attemptCount + 1.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE Notification n
        SET n.status = com.liveclassassignment.notification.domain.NotificationStatus.DEAD_LETTER,
            n.attemptCount = n.attemptCount + 1,
            n.lastError = :error,
            n.lockedBy = NULL,
            n.lockedUntil = NULL
        WHERE n.id = :id
          AND n.status = com.liveclassassignment.notification.domain.NotificationStatus.PROCESSING
          AND n.lockedBy = :workerId
        """)
    int markDeadLetterCas(@Param("id") Long id,
                          @Param("workerId") String workerId,
                          @Param("error") String error);

    /**
     * DEAD_LETTER 부활 CAS — 운영자가 동시에 retry 호출해도 한 트랜잭션만 영향 1.
     * 영향 행 수:
     *   1: DEAD_LETTER → PENDING 부활 성공, restoreCount + 1
     *   0: 이미 다른 운영자가 부활시켰거나 존재 X — 호출자가 분기
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE Notification n
        SET n.status = com.liveclassassignment.notification.domain.NotificationStatus.PENDING,
            n.attemptCount = 0,
            n.nextAttemptAt = :now,
            n.lockedBy = NULL,
            n.lockedUntil = NULL,
            n.restoredBy = :restoredBy,
            n.restoredAt = :now,
            n.restoreCount = n.restoreCount + 1
        WHERE n.id = :id
          AND n.status = com.liveclassassignment.notification.domain.NotificationStatus.DEAD_LETTER
        """)
    int retryFromDeadLetterCas(@Param("id") Long id,
                               @Param("restoredBy") Long restoredBy,
                               @Param("now") LocalDateTime now);

    /**
     * 읽음 처리 CAS — 본인 알림이고 아직 안 읽은 경우만 readAt 설정.
     * 여러 기기에서 동시에 read 요청이 오는 시나리오에서 dirty checking + @Version
     * 으로 OptimisticLockException 이 나는 결함을 회피한다. 영향 행 수:
     *   1: 첫 read, readAt 갱신
     *   0: 이미 읽음 / 다른 사용자 / 존재 X — 호출자가 분기
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE Notification n
        SET n.readAt = :now
        WHERE n.id = :id
          AND n.recipientId = :callerId
          AND n.readAt IS NULL
        """)
    int markReadCas(@Param("id") Long id,
                    @Param("callerId") Long callerId,
                    @Param("now") LocalDateTime now);

    /**
     * Worker-agnostic sweeper — 다른 CAS 와 달리 lockedBy 검증 없이 만료된 락을 일괄 회수.
     * 워커가 죽으면 lockedBy 정보가 의미 없어지므로 의도된 차이.
     *
     * 회수: PROCESSING 인데 lockedUntil 만료된 row를 PENDING으로 되돌림.
     * 워커가 죽었거나 lockTtl 안에 끝나지 못한 경우 복구.
     * @return 회수된 행 수
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE Notification n
        SET n.status = com.liveclassassignment.notification.domain.NotificationStatus.PENDING,
            n.lockedBy = NULL,
            n.lockedUntil = NULL
        WHERE n.status = com.liveclassassignment.notification.domain.NotificationStatus.PROCESSING
          AND n.lockedUntil IS NOT NULL
          AND n.lockedUntil < :now
        """)
    int recoverStuckBefore(@Param("now") LocalDateTime now);
}
