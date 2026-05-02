package com.liveclassassignment.notification.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import java.time.LocalDateTime;
import java.util.Objects;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

@Entity
@EntityListeners(AuditingEntityListener.class)
@Table(
    name = "notification",
    indexes = {
        @Index(name = "ix_notification_status_next", columnList = "status, next_attempt_at"),
        @Index(name = "ix_notification_recipient_created", columnList = "recipient_id, created_at"),
        @Index(name = "ix_notification_status_locked_until", columnList = "status, locked_until")
    },
    uniqueConstraints = {
        @UniqueConstraint(name = "uq_notification_dedup_key", columnNames = "dedup_key")
    }
)
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Notification {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "recipient_id", nullable = false)
    private Long recipientId;

    /**
     * 등록 호출자 ID (X-User-Id 헤더). 알림을 트리거한 주체 — 시스템 어드민일
     * 수도, 도메인 서비스(결제 등)일 수도 있다. 운영 감사 / 잘못된 알림 추적용.
     * 동일 dedupKey 로 들어온 후속 PUT 호출은 본문 자체가 무시되므로
     * requested_by 도 최초 등록자만 보존된다 — 즉 "최초 호출자 = 책임자".
     */
    @Column(name = "requested_by", nullable = false)
    private Long requestedBy;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 50)
    private NotificationType type;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private NotificationChannel channel;

    @Column(name = "reference_type", length = 50)
    private String referenceType;

    @Column(name = "reference_id")
    private Long referenceId;

    @Column(name = "dedup_key", nullable = false, unique = true, length = 255)
    private String dedupKey;

    @Column(columnDefinition = "TEXT")
    private String payload;

    @Column(name = "rendered_subject", length = 500)
    private String renderedSubject;

    @Column(name = "rendered_body", columnDefinition = "TEXT")
    private String renderedBody;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private NotificationStatus status;

    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;

    @Column(name = "max_attempts", nullable = false)
    private int maxAttempts;

    @Column(name = "next_attempt_at", nullable = false)
    private LocalDateTime nextAttemptAt;

    @Column(name = "scheduled_at")
    private LocalDateTime scheduledAt;

    @Column(name = "last_error", length = 1000)
    private String lastError;

    @Column(name = "locked_by", length = 64)
    private String lockedBy;

    @Column(name = "locked_until")
    private LocalDateTime lockedUntil;

    @Column(name = "read_at")
    private LocalDateTime readAt;

    /**
     * DEAD_LETTER 상태에서 운영자가 수동 재시도(POST /admin/.../retry)를 트리거한
     * 호출자 ID. 부활 이력 추적용. 부활된 적 없으면 NULL.
     */
    @Column(name = "restored_by")
    private Long restoredBy;

    /** 가장 최근 수동 재시도 시각. 부활된 적 없으면 NULL. */
    @Column(name = "restored_at")
    private LocalDateTime restoredAt;

    /**
     * 수동 재시도 누적 횟수. 운영 진단용 — 같은 알림이 반복적으로 부활/실패한다면
     * 외부 원인(잘못된 수신자 정보 등)을 의심해야 함.
     */
    @Column(name = "restore_count", nullable = false)
    private int restoreCount;

    @Version
    @Column(nullable = false)
    private Long version;

    @CreatedDate
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @LastModifiedDate
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @Column(name = "sent_at")
    private LocalDateTime sentAt;

    public static Notification newPending(
        Long recipientId,
        Long requestedBy,
        NotificationType type,
        NotificationChannel channel,
        String referenceType,
        Long referenceId,
        String dedupKey,
        String payload,
        int maxAttempts,
        LocalDateTime scheduledAt,
        LocalDateTime now
    ) {
        if (recipientId == null) throw new IllegalArgumentException("recipientId required");
        if (requestedBy == null) throw new IllegalArgumentException("requestedBy required");
        if (type == null) throw new IllegalArgumentException("type required");
        if (channel == null) throw new IllegalArgumentException("channel required");
        if (dedupKey == null || dedupKey.isBlank()) throw new IllegalArgumentException("dedupKey required");
        if (dedupKey.length() > 255) {
            // DB 컬럼 VARCHAR(255). 사전 차단으로 saveAndFlush 시 DataIntegrityViolation
            // 으로 떨어지지 않게 → 클라이언트에 400(ILLEGAL_ARGUMENT) 명확한 응답.
            // NotificationCommandService.register 진입점에도 동일 검증이 있으나 도메인
            // 응집을 위해 양쪽 유지 — newPending 이 단독 사용될 때(단위 테스트 등) 도 안전.
            throw new IllegalArgumentException("dedupKey too long: max 255, was " + dedupKey.length());
        }
        if (maxAttempts <= 0) throw new IllegalArgumentException("maxAttempts must be positive");

        Notification n = new Notification();
        n.recipientId = recipientId;
        n.requestedBy = requestedBy;
        n.type = type;
        n.channel = channel;
        n.referenceType = referenceType;
        n.referenceId = referenceId;
        n.dedupKey = dedupKey;
        n.payload = payload;
        n.maxAttempts = maxAttempts;
        n.attemptCount = 0;
        n.status = NotificationStatus.PENDING;
        n.scheduledAt = scheduledAt;
        n.nextAttemptAt = scheduledAt != null ? scheduledAt : now;
        return n;
    }

    public void markProcessing(String workerId, LocalDateTime lockedUntil) {
        if (status != NotificationStatus.PENDING) {
            throw new NotificationStateException("cannot mark PROCESSING from " + status);
        }
        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("workerId required");
        }
        if (lockedUntil == null) {
            throw new IllegalArgumentException("lockedUntil required");
        }
        this.status = NotificationStatus.PROCESSING;
        this.lockedBy = workerId;
        this.lockedUntil = lockedUntil;
    }

    public void markSent(LocalDateTime now) {
        if (status != NotificationStatus.PROCESSING) {
            throw new NotificationStateException("cannot mark SENT from " + status);
        }
        if (now == null) {
            throw new IllegalArgumentException("now required");
        }
        this.status = NotificationStatus.SENT;
        this.sentAt = now;
        this.lockedBy = null;
        this.lockedUntil = null;
        this.lastError = null;
    }

    public void markFailed(String error, LocalDateTime nextAttemptAt) {
        if (status != NotificationStatus.PROCESSING) {
            throw new NotificationStateException("cannot mark FAILED from " + status);
        }
        this.attemptCount++;
        this.lastError = LastErrorMessages.truncate(error);
        this.lockedBy = null;
        this.lockedUntil = null;
        if (attemptCount >= maxAttempts) {
            this.status = NotificationStatus.DEAD_LETTER;
        } else {
            if (nextAttemptAt == null) {
                throw new IllegalArgumentException("nextAttemptAt required when retrying");
            }
            this.status = NotificationStatus.PENDING;
            this.nextAttemptAt = nextAttemptAt;
        }
    }

    /**
     * 읽음 처리 — in-memory 검증 용도.
     *
     * production 흐름은 NotificationCommandService.markAsRead 가 Repository 의 CAS
     * UPDATE(markReadIfUnread) 를 직접 호출해 동시 read 시 OptimisticLockException
     * 을 회피한다. 따라서 본 도메인 메서드는 production path 에선 호출되지 않는다.
     * 단위 테스트(readIdempotent) 와 향후 hybrid 사용 가능성을 위해 보존.
     */
    public void markRead(LocalDateTime now) {
        if (this.readAt == null) {
            this.readAt = now;
        }
    }

    /**
     * 수동 재시도 — in-memory 검증 용도.
     *
     * production 흐름은 NotificationCommandService.manualRetry 가 Repository 의 CAS
     * UPDATE(retryFromDeadLetterCas) 를 직접 호출해 동시 retry 시 OptimisticLockException
     * 을 회피한다. 따라서 본 도메인 메서드는 production path 에선 호출되지 않는다.
     * 단위 테스트와 향후 hybrid 사용 가능성을 위해 보존.
     */
    public void resetForManualRetry(LocalDateTime now, Long restoredBy) {
        if (status != NotificationStatus.DEAD_LETTER) {
            throw new NotificationStateException("manual retry allowed only from DEAD_LETTER, was " + status);
        }
        if (restoredBy == null) {
            throw new IllegalArgumentException("restoredBy required");
        }
        if (now == null) {
            throw new IllegalArgumentException("now required");
        }
        this.status = NotificationStatus.PENDING;
        this.attemptCount = 0;
        this.nextAttemptAt = now;
        this.lockedBy = null;
        this.lockedUntil = null;
        this.restoredBy = restoredBy;
        this.restoredAt = now;
        this.restoreCount++;
    }

    /**
     * 호출자가 본 알림의 수신자(recipient)인지 검증. 다르면 NotificationNotFoundException.
     * 존재 자체를 숨기는 게 의도 — 다른 사용자의 알림 ID 추측 공격 방지.
     */
    public void assertOwnedBy(Long callerId) {
        if (!Objects.equals(this.recipientId, callerId)) {
            throw new NotificationNotFoundException(this.id);
        }
    }
}
