package com.liveclassassignment.notification.infrastructure.sender;

import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationChannel;
import java.time.Duration;

public interface NotificationSender {

    NotificationChannel channel();

    /**
     * @throws SenderFailureException 재시도 가능한 일시적 실패
     * @throws PermanentSenderFailureException 재시도 무의미한 영구 실패 (즉시 DEAD_LETTER)
     */
    void send(Notification notification);

    /**
     * 외부 호출 timeout 가이드. 운영 도입 시 lockTtl 은 max(timeout) × 2 이상으로
     * 설정해야 sender 가 lockTtl 안에 끝날 보장이 생긴다 (그렇지 않으면 H4 race
     * 로 중복 발송 빈도 증가).
     *
     * 본 mock 환경에서는 즉시 반환이라 효과 없으나, 인터페이스에 명시해 운영
     * 어댑터(SES/SendGrid/FCM) 구현 시 강제됨을 알린다.
     */
    default Duration timeout() {
        return Duration.ofSeconds(30);
    }
}
