package com.liveclassassignment.notification.application;

import com.liveclassassignment.notification.application.dto.NotificationResponse;
import com.liveclassassignment.notification.application.dto.RegisterNotificationRequest;
import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationRepository;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Objects;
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
        if (requestedBy == null) {
            throw new IllegalArgumentException("requestedBy required");
        }

        return repository.findByDedupKey(dedupKey)
            .map(RegistrationResult::alreadyExists)
            .orElseGet(() -> insertOrLoseRace(dedupKey, requestedBy, req));
    }

    /**
     * 읽음 처리 — 멱등.
     * 여러 기기에서 동시에 read 요청이 와도 최초 한 번만 readAt 이 기록되고,
     * 이후 호출은 기존 readAt 을 그대로 보존한다 (Notification.markRead 가 보장).
     */
    @Transactional
    public NotificationResponse markAsRead(Long id, Long callerId) {
        Notification n = repository.findById(id)
            .orElseThrow(() -> new NotificationNotFoundException(id));
        if (!Objects.equals(n.getRecipientId(), callerId)) {
            throw new NotificationNotFoundException(id);
        }
        n.markRead(LocalDateTime.now(clock));
        return NotificationResponse.from(n);
    }

    /**
     * DEAD_LETTER 수동 재시도.
     * 정책: attemptCount 를 0으로 초기화. 운영자가 외부 원인(예: SMTP 복구, 잘못된
     * 수신자 정보 수정)을 해결한 뒤 명시적으로 재시도하는 행위이므로, 누적 시도 횟수가
     * 아닌 새 시도로 간주한다. lastError 는 보존 (직전 실패 사유 추적용).
     * restoredBy/At/Count 가 audit 컬럼으로 보존되어 누가 언제 몇 번째 부활시켰는지
     * 추적 가능.
     */
    @Transactional
    public NotificationResponse manualRetry(Long id, Long restoredBy) {
        if (restoredBy == null) {
            throw new IllegalArgumentException("restoredBy required");
        }
        Notification n = repository.findById(id)
            .orElseThrow(() -> new NotificationNotFoundException(id));
        n.resetForManualRetry(LocalDateTime.now(clock), restoredBy);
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
            return repository.findByDedupKey(dedupKey)
                .map(RegistrationResult::alreadyExists)
                .orElseThrow(() -> new IllegalStateException(
                    "UNIQUE conflict on dedupKey '" + dedupKey + "' but row not found", race));
        }
    }
}
