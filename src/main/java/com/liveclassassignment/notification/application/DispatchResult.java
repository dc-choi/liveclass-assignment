package com.liveclassassignment.notification.application;

public enum DispatchResult {
    /** 락 획득 실패 — 다른 워커가 처리 중이거나 상태가 PENDING이 아님. */
    SKIPPED,
    /** 발송 성공, SENT 전이. */
    SENT,
    /** 발송 실패, 재시도 예약 (PENDING + nextAttemptAt 갱신). */
    RETRYING,
    /** 발송 실패, 재시도 한도 초과 → DEAD_LETTER. */
    DEAD_LETTERED,
    /**
     * Sender 호출은 끝났으나 finalize 시점에 락이 더 이상 우리 워커 소유가 아님
     * (lockTtl 만료로 reaper 가 회수했거나 다른 워커가 가져감). 이미 외부에 발송이
     * 완료됐을 수도 있으므로 at-least-once 시나리오. 운영 진단용 로그를 남기되
     * 다른 결과로 둔갑시키지 않는다.
     */
    LOST_LOCK
}
