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

    boolean existsByDedupKey(String dedupKey);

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
     * createdAt 오름차순으로 오래된 알림부터 처리.
     */
    @Query("""
        SELECT n.id
        FROM Notification n
        WHERE n.status = com.liveclassassignment.notification.domain.NotificationStatus.PENDING
          AND n.nextAttemptAt <= :now
          AND (n.lockedUntil IS NULL OR n.lockedUntil < :now)
        ORDER BY n.createdAt ASC
        """)
    List<Long> findDispatchableIds(@Param("now") LocalDateTime now, Pageable pageable);

    /**
     * Stuck 회수: PROCESSING 인데 lockedUntil 만료된 row를 PENDING으로 되돌림.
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
