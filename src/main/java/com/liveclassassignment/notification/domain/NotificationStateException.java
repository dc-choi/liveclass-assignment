package com.liveclassassignment.notification.domain;

/**
 * 도메인 상태 전이 가드 위반 시 던지는 예외.
 * IllegalStateException 을 상속해 일반 자바 의미는 유지하되, GlobalExceptionHandler
 * 가 도메인 위반(409)과 서비스 내부 버그(500)를 분리할 수 있도록 별도 타입으로 둔다.
 *
 * 광범위한 IllegalStateException 을 모두 409 로 둔갑시키면 EntityManager 닫힘이나
 * ThreadLocal 손상 같은 진짜 서버 버그가 클라이언트 잘못으로 보이게 되어 알람을
 * 놓치는 위험이 있음 — 그 분리를 위해 도입.
 */
public class NotificationStateException extends IllegalStateException {

    public NotificationStateException(String message) {
        super(message);
    }
}
