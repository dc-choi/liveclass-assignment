package com.liveclassassignment.notification.domain;

/**
 * last_error 컬럼에 들어가는 실패 메시지의 길이 정책. 도메인 메서드(Notification.markFailed)
 * 와 finalizer 의 SQL CAS 양쪽에서 사용 — 두 경로 모두 같은 길이 한계를 적용해
 * DB INSERT/UPDATE 실패를 막는다.
 */
public final class LastErrorMessages {

    public static final int MAX_LENGTH = 1000;

    private LastErrorMessages() {}

    public static String truncate(String error) {
        if (error == null) return null;
        return error.length() <= MAX_LENGTH ? error : error.substring(0, MAX_LENGTH);
    }
}
