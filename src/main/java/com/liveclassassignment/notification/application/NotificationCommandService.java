package com.liveclassassignment.notification.application;

import com.liveclassassignment.notification.application.dto.NotificationResponse;
import com.liveclassassignment.notification.application.dto.RegisterNotificationRequest;
import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationNotFoundException;
import com.liveclassassignment.notification.domain.NotificationRepository;
import com.liveclassassignment.notification.domain.NotificationStateException;
import com.liveclassassignment.notification.domain.NotificationStatus;
import java.time.Clock;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class NotificationCommandService {

    private final NotificationRepository repository;
    private final NotificationProperties properties;
    private final Clock clock;

    /**
     * 멱등 등록.
     *
     * 의도적으로 메서드 레벨 @Transactional 을 두지 않는다 — 사전 read 와
     * saveAndFlush 가 각각 SimpleJpaRepository 의 자동 트랜잭션으로 분리 commit
     * 되어야, 동시 INSERT race 시 한 트랜잭션이 commit 한 row 를 다른 트랜잭션이
     * catch 후 재조회로 회수할 수 있다. @Transactional 로 묶으면 catch 시점에도
     * 같은 트랜잭션이라 race 상대 row 가 안 보여 IllegalStateException 으로
     * 떨어진다.
     */
    public RegistrationResult register(String dedupKey, Long requestedBy, RegisterNotificationRequest req) {
        if (dedupKey == null || dedupKey.isBlank()) {
            throw new IllegalArgumentException("dedupKey required");
        }
        // 진입점 fail-fast: DB 조회 전에 길이 차단. 도메인 메서드(newPending)에도
        // 동일 검증 있으나 진입점 검증이 더 빠르고 명시적.
        if (dedupKey.length() > 255) {
            throw new IllegalArgumentException("dedupKey too long: max 255, was " + dedupKey.length());
        }
        if (requestedBy == null) {
            throw new IllegalArgumentException("requestedBy required");
        }

        return repository.findByDedupKey(dedupKey)
            .map(RegistrationResult::alreadyExists)
            .orElseGet(() -> insertOrLoseRace(dedupKey, requestedBy, req));
    }

    /**
     * 읽음 처리 — 멱등.
     *
     * CAS UPDATE 로 readAt 갱신 (id + recipientId + readAt IS NULL 조건). 여러 기기에서
     * 동시에 read 요청이 와도 한 트랜잭션은 영향 1, 나머지는 영향 0 — 둘 다 OK 응답.
     * 이전 dirty checking + @Version 방식은 동시 호출 시 OptimisticLockException 으로
     * 한 쪽이 500 응답을 받는 결함이 있었다.
     *
     * 소유자 검증은 두 단계:
     *  1) CAS WHERE 조건의 recipientId 매칭 — 잘못된 사용자가 read 못 하게
     *  2) findById 후 assertOwnedBy — 본인 알림 외엔 NotFound 응답 보장
     */
    @Transactional
    public NotificationResponse markAsRead(Long id, Long callerId) {
        repository.markReadIfUnread(id, callerId, LocalDateTime.now(clock));
        Notification n = repository.findById(id)
            .orElseThrow(() -> new NotificationNotFoundException(id));
        n.assertOwnedBy(callerId);
        return NotificationResponse.from(n);
    }

    /**
     * DEAD_LETTER 수동 재시도 — CAS UPDATE 로 동시 호출 안전.
     *
     * 정책: attemptCount 를 0으로 초기화. 운영자가 외부 원인(예: SMTP 복구, 잘못된
     * 수신자 정보 수정)을 해결한 뒤 명시적으로 재시도하는 행위이므로, 누적 시도 횟수가
     * 아닌 새 시도로 간주한다. lastError 는 보존 (직전 실패 사유 추적용).
     * restoredBy/At/Count 가 audit 컬럼으로 보존.
     *
     * 두 운영자가 동시에 retry 호출해도:
     *  - 한 트랜잭션은 영향 1 → 부활 성공, restoreCount + 1
     *  - 다른 트랜잭션은 영향 0 → 멱등 응답 (이미 부활됨)
     *  - 잘못된 상태(SENT/PROCESSING)에서 호출 시: 영향 0 + status != PENDING →
     *    NotificationStateException → 409 INVALID_STATE
     */
    @Transactional
    public NotificationResponse manualRetry(Long id, Long restoredBy) {
        if (restoredBy == null) {
            throw new IllegalArgumentException("restoredBy required");
        }
        repository.retryFromDeadLetterCas(id, restoredBy, LocalDateTime.now(clock));
        Notification n = repository.findById(id)
            .orElseThrow(() -> new NotificationNotFoundException(id));
        // CAS 영향 0 인 경우: 이미 부활됨(PENDING) 또는 다른 상태(SENT/PROCESSING)
        // PENDING 이 아니면 잘못된 상태 자원에 retry 호출한 것 — 거부.
        // 메시지에 현재 status 를 노출하지 않음 — 어드민 인증 부재 환경에서 임의 ID 의
        // 상태 정보가 누출되는 것을 막는다 (운영에선 어드민 인증으로도 막힘).
        if (n.getStatus() != NotificationStatus.PENDING) {
            throw new NotificationStateException("notification not in retryable state");
        }
        return NotificationResponse.from(n);
    }

    private RegistrationResult insertOrLoseRace(String dedupKey, Long requestedBy, RegisterNotificationRequest req) {
        LocalDateTime now = LocalDateTime.now(clock);
        int maxAttempts = req.maxAttempts() != null
            ? req.maxAttempts()
            : properties.retry().maxAttempts();

        Notification candidate = Notification.newPending(
            req.recipientId(),
            requestedBy,
            req.type(),
            req.channel(),
            req.referenceType(),
            req.referenceId(),
            dedupKey,
            req.payload(),
            maxAttempts,
            req.scheduledAt(),
            now
        );

        try {
            return RegistrationResult.created(repository.saveAndFlush(candidate));
        } catch (DataIntegrityViolationException race) {
            // DataIntegrityViolation 은 dedup_key UNIQUE 충돌 외에도 다른 제약 위반
            // (NOT NULL, FK 등) 으로 발생할 수 있다. 본 스키마에는 FK 가 없고 NOT NULL
            // 검증은 DTO @Valid 에서 차단되므로, catch 시점에 도달하는 violation 은
            // 사실상 dedup_key 충돌. 이 가정이 깨지는 경우(미래 스키마 변경 등)
            // findByDedupKey 가 빈 결과 → IllegalStateException 으로 fail-fast.
            return repository.findByDedupKey(dedupKey)
                .map(RegistrationResult::alreadyExists)
                .orElseThrow(() -> new IllegalStateException(
                    "UNIQUE conflict on dedupKey '" + dedupKey + "' but row not found", race));
        }
    }
}
