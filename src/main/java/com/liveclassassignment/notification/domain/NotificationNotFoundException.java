package com.liveclassassignment.notification.domain;

/**
 * 알림이 존재하지 않거나 호출자에게 소유권이 없을 때 던진다. 소유자 검증 실패도
 * NotFound 로 표현하는 이유는 존재 자체를 숨기기 위함 (다른 사용자의 알림 ID 를
 * 추측해 존재 여부를 알아내는 것을 막음).
 */
public class NotificationNotFoundException extends RuntimeException {

    public NotificationNotFoundException(Long id) {
        super("notification not found: id=" + id);
    }
}
