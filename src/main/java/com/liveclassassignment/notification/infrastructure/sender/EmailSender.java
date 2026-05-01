package com.liveclassassignment.notification.infrastructure.sender;

import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationChannel;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class EmailSender implements NotificationSender {

    private static final Logger log = LoggerFactory.getLogger(EmailSender.class);

    private final double failureRate;

    public EmailSender(@Value("${notification.mock.email.failure-rate:0.0}") double failureRate) {
        if (failureRate < 0 || failureRate > 1) {
            throw new IllegalArgumentException("failureRate must be in [0, 1]: " + failureRate);
        }
        this.failureRate = failureRate;
    }

    @Override
    public NotificationChannel channel() {
        return NotificationChannel.EMAIL;
    }

    @Override
    public void send(Notification notification) {
        // ThreadLocalRandom — 멀티 워커 스레드 간 contention 없음.
        // mock 이라 실제 SMTP 호출 대신 로그 출력 + 의도적 실패 시뮬레이션.
        if (failureRate > 0 && ThreadLocalRandom.current().nextDouble() < failureRate) {
            log.warn("[EMAIL] mock failure: dedupKey={} attempt={}",
                notification.getDedupKey(), notification.getAttemptCount() + 1);
            throw new SenderFailureException(
                "simulated email failure (rate=" + failureRate + ")");
        }
        log.info("[EMAIL] sent: recipientId={} type={} dedupKey={} attempt={}",
            notification.getRecipientId(),
            notification.getType(),
            notification.getDedupKey(),
            notification.getAttemptCount() + 1);
    }
}
