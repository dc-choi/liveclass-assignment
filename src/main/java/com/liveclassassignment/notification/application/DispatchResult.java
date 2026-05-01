package com.liveclassassignment.notification.application;

public enum DispatchResult {
    /** 락 획득 실패 — 다른 워커가 처리 중이거나 상태가 PENDING이 아님. */
    SKIPPED,
    /** 발송 성공, SENT 전이. */
    SENT,
    /** 발송 실패, 재시도 예약 (PENDING + nextAttemptAt 갱신). */
    RETRYING,
    /** 발송 실패, 재시도 한도 초과 → DEAD_LETTER. */
    DEAD_LETTERED
}
