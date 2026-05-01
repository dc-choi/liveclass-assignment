package com.liveclassassignment.notification.infrastructure.scheduler;

import com.liveclassassignment.notification.domain.NotificationRepository;
import java.time.Clock;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 워커가 락을 잡고 죽었거나 lockTtl 안에 끝나지 못한 알림을 PENDING으로 회수한다.
 *
 * 정책:
 *  - attemptCount 는 증가시키지 않는다. 스턱은 발송 실패가 아닐 수도 있고
 *    (워커 사망/네트워크 단절), 워커가 lockTtl 만료 직후 늦게 markSent를 시도하는
 *    레이스도 있다. 보수적으로 대응 — 한 번 더 발송될 가능성을 감수하더라도
 *    유실되지 않게 한다 (at-least-once).
 *  - 같은 폴링 주기에 PENDING으로 회수된 알림은 곧 다른 워커가 픽업한다.
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(
    prefix = "notification.worker",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = false
)
public class StuckNotificationReaper {

    private static final Logger log = LoggerFactory.getLogger(StuckNotificationReaper.class);

    private final NotificationRepository repository;
    private final Clock clock;

    @Scheduled(fixedDelayString = "${notification.reaper.fixed-delay-ms:60000}")
    @Transactional
    public void recoverStuck() {
        LocalDateTime now = LocalDateTime.now(clock);
        int recovered = repository.recoverStuckBefore(now);
        if (recovered > 0) {
            log.warn("recovered {} stuck notifications (lock expired)", recovered);
        }
    }
}
