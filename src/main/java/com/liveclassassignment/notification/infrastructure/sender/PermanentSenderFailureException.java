package com.liveclassassignment.notification.infrastructure.sender;

/**
 * 재시도가 의미 없는 영구 실패 — 예: SMTP 4xx (잘못된 수신자), 인증 실패, 정책 거부.
 * Dispatcher 가 이 예외를 감지하면 attemptCount 만 증가시키고 즉시 DEAD_LETTER 로
 * 전이한다. 5번 × 외부 호출 비용 낭비를 막기 위함.
 *
 * 운영자는 DEAD_LETTER 보관 알림을 검토해 외부 원인(잘못된 이메일 주소 등)을
 * 교정한 뒤 admin retry 로 부활시킬 수 있다.
 */
public class PermanentSenderFailureException extends SenderFailureException {

    public PermanentSenderFailureException(String message) {
        super(message);
    }

    public PermanentSenderFailureException(String message, Throwable cause) {
        super(message, cause);
    }
}
