package com.liveclassassignment.notification.infrastructure.sender;

import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationChannel;
import java.util.Random;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class EmailSender implements NotificationSender {

    private static final Logger log = LoggerFactory.getLogger(EmailSender.class);

    private final double failureRate;
    private final Random random;

    @Autowired
    public EmailSender(@Value("${notification.mock.email.failure-rate:0.0}") double failureRate) {
        this(failureRate, new Random());
    }

    EmailSender(double failureRate, Random random) {
        if (failureRate < 0 || failureRate > 1) {
            throw new IllegalArgumentException("failureRate must be in [0, 1]: " + failureRate);
        }
        this.failureRate = failureRate;
        this.random = random;
    }

    @Override
    public NotificationChannel channel() {
        return NotificationChannel.EMAIL;
    }

    @Override
    public void send(Notification notification) {
        if (failureRate > 0 && random.nextDouble() < failureRate) {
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
