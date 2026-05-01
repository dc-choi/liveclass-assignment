package com.liveclassassignment.notification.infrastructure.sender;

import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationChannel;

public interface NotificationSender {

    NotificationChannel channel();

    /**
     * @throws SenderFailureException 일시적/영구적 발송 실패. 호출자가 재시도/DEAD_LETTER 정책으로 처리한다.
     */
    void send(Notification notification);
}
