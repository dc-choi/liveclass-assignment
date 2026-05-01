package com.liveclassassignment.notification.application;

import java.time.LocalDateTime;

public interface RetryPolicy {

    /**
     * 다음 재시도 시각 계산.
     * @param attemptCount 방금 실패까지 포함한 시도 횟수 (1 이상)
     */
    LocalDateTime nextAttemptAt(int attemptCount, LocalDateTime now);
}
