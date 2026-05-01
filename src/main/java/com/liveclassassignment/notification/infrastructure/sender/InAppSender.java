package com.liveclassassignment.notification.infrastructure.sender;

import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class InAppSender implements NotificationSender {

    private static final Logger log = LoggerFactory.getLogger(InAppSender.class);

    @Override
    public NotificationChannel channel() {
        return NotificationChannel.IN_APP;
    }

    @Override
    public void send(Notification notification) {
        // 인앱 알림은 별도 외부 호출이 없다. DB row 자체가 인박스이므로
        // SENT 마킹만으로 사용자 목록 조회에 즉시 노출된다.
        // 추후 푸시 알림(FCM/APNs)은 이 자리를 어댑터로 교체하여 도입 가능.
        log.info("[IN_APP] inbox stored: recipientId={} type={} dedupKey={}",
            notification.getRecipientId(),
            notification.getType(),
            notification.getDedupKey());
    }
}
