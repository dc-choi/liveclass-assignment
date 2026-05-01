package com.liveclassassignment.notification.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class NotificationTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 5, 1, 10, 0);

    private Notification newSample() {
        return Notification.newPending(
            42L,
            7L,
            NotificationType.ENROLLMENT_COMPLETED,
            NotificationChannel.EMAIL,
            "ENROLLMENT",
            123L,
            "enrollment-completed:42:e-1",
            "{\"className\":\"Spring Basics\"}",
            5,
            null,
            NOW
        );
    }

    @Nested
    @DisplayName("팩토리")
    class Factory {

        @Test
        @DisplayName("newPending — 기본값 검증")
        void newPending_defaults() {
            Notification n = newSample();

            assertThat(n.getStatus()).isEqualTo(NotificationStatus.PENDING);
            assertThat(n.getAttemptCount()).isZero();
            assertThat(n.getMaxAttempts()).isEqualTo(5);
            assertThat(n.getNextAttemptAt()).isEqualTo(NOW);
            assertThat(n.getScheduledAt()).isNull();
            assertThat(n.getDedupKey()).isEqualTo("enrollment-completed:42:e-1");
        }

        @Test
        @DisplayName("scheduledAt 지정 시 nextAttemptAt도 동일")
        void newPending_scheduled() {
            LocalDateTime later = NOW.plusHours(1);
            Notification n = Notification.newPending(
                42L, 7L, NotificationType.CLASS_D1, NotificationChannel.IN_APP,
                null, null, "class-d1:42:c-9", null, 3, later, NOW
            );

            assertThat(n.getNextAttemptAt()).isEqualTo(later);
            assertThat(n.getScheduledAt()).isEqualTo(later);
        }

        @Test
        @DisplayName("필수 인자 누락 시 IllegalArgumentException")
        void newPending_validation() {
            // recipientId null
            assertThatThrownBy(() -> Notification.newPending(
                null, 7L, NotificationType.CLASS_D1, NotificationChannel.IN_APP,
                null, null, "k", null, 3, null, NOW
            )).isInstanceOf(IllegalArgumentException.class);

            // requestedBy null — 책임 추적 누락 거부
            assertThatThrownBy(() -> Notification.newPending(
                1L, null, NotificationType.CLASS_D1, NotificationChannel.IN_APP,
                null, null, "k", null, 3, null, NOW
            )).isInstanceOf(IllegalArgumentException.class)
              .hasMessageContaining("requestedBy");

            assertThatThrownBy(() -> Notification.newPending(
                1L, 7L, NotificationType.CLASS_D1, NotificationChannel.IN_APP,
                null, null, " ", null, 3, null, NOW
            )).isInstanceOf(IllegalArgumentException.class);

            assertThatThrownBy(() -> Notification.newPending(
                1L, 7L, NotificationType.CLASS_D1, NotificationChannel.IN_APP,
                null, null, "k", null, 0, null, NOW
            )).isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("requestedBy 보존 — 호출자 ID 가 그대로 저장된다")
        void newPending_preserves_requested_by() {
            Notification n = newSample();
            assertThat(n.getRequestedBy()).isEqualTo(7L);
            assertThat(n.getRecipientId()).isEqualTo(42L);
        }
    }

    @Nested
    @DisplayName("상태 전이")
    class Transition {

        @Test
        @DisplayName("PENDING → PROCESSING")
        void pendingToProcessing() {
            Notification n = newSample();

            n.markProcessing("worker-1", NOW.plusMinutes(5));

            assertThat(n.getStatus()).isEqualTo(NotificationStatus.PROCESSING);
            assertThat(n.getLockedBy()).isEqualTo("worker-1");
            assertThat(n.getLockedUntil()).isEqualTo(NOW.plusMinutes(5));
        }

        @Test
        @DisplayName("PROCESSING → SENT — 락 해제 + sentAt 기록")
        void processingToSent() {
            Notification n = newSample();
            n.markProcessing("worker-1", NOW.plusMinutes(5));

            LocalDateTime sentTime = NOW.plusSeconds(2);
            n.markSent(sentTime);

            assertThat(n.getStatus()).isEqualTo(NotificationStatus.SENT);
            assertThat(n.getSentAt()).isEqualTo(sentTime);
            assertThat(n.getLockedBy()).isNull();
            assertThat(n.getLockedUntil()).isNull();
            assertThat(n.getLastError()).isNull();
        }

        @Test
        @DisplayName("PROCESSING → 실패 (재시도 한도 미만) → PENDING + nextAttemptAt 갱신")
        void processingToFailedRetry() {
            Notification n = newSample();
            n.markProcessing("worker-1", NOW.plusMinutes(5));

            LocalDateTime nextAttempt = NOW.plusMinutes(1);
            n.markFailed("SMTP 502", nextAttempt);

            assertThat(n.getStatus()).isEqualTo(NotificationStatus.PENDING);
            assertThat(n.getAttemptCount()).isEqualTo(1);
            assertThat(n.getNextAttemptAt()).isEqualTo(nextAttempt);
            assertThat(n.getLastError()).isEqualTo("SMTP 502");
            assertThat(n.getLockedBy()).isNull();
            assertThat(n.getLockedUntil()).isNull();
        }

        @Test
        @DisplayName("PROCESSING → 실패 반복, attemptCount == maxAttempts → DEAD_LETTER")
        void processingToDeadLetter() {
            Notification n = newSample();
            for (int i = 0; i < 5; i++) {
                n.markProcessing("worker-1", NOW.plusMinutes(5));
                n.markFailed("err-" + i, NOW.plusMinutes(1));
            }

            assertThat(n.getStatus()).isEqualTo(NotificationStatus.DEAD_LETTER);
            assertThat(n.getAttemptCount()).isEqualTo(5);
            assertThat(n.getLastError()).isEqualTo("err-4");
            assertThat(n.getLockedBy()).isNull();
        }

        @Test
        @DisplayName("DEAD_LETTER에서 markFailed 직접 호출 — IllegalStateException")
        void deadLetterCannotFailAgain() {
            Notification n = newSample();
            for (int i = 0; i < 5; i++) {
                n.markProcessing("worker-1", NOW.plusMinutes(5));
                n.markFailed("err", NOW.plusMinutes(1));
            }

            assertThat(n.getStatus()).isEqualTo(NotificationStatus.DEAD_LETTER);
            assertThatThrownBy(() -> n.markFailed("again", NOW.plusMinutes(1)))
                .isInstanceOf(IllegalStateException.class);
        }

        @Test
        @DisplayName("PENDING에서 직접 SENT — IllegalStateException (PROCESSING 거쳐야 함)")
        void pendingCannotJumpToSent() {
            Notification n = newSample();

            assertThatThrownBy(() -> n.markSent(NOW))
                .isInstanceOf(IllegalStateException.class);
        }

        @Test
        @DisplayName("recoverStuck — PROCESSING이면 PENDING으로 복귀, attemptCount는 유지")
        void recoverStuckProcessing() {
            Notification n = newSample();
            n.markProcessing("dead-worker", NOW.plusMinutes(5));
            int countBefore = n.getAttemptCount();

            n.recoverStuck();

            assertThat(n.getStatus()).isEqualTo(NotificationStatus.PENDING);
            assertThat(n.getAttemptCount()).isEqualTo(countBefore);
            assertThat(n.getLockedBy()).isNull();
            assertThat(n.getLockedUntil()).isNull();
        }

        @Test
        @DisplayName("recoverStuck — SENT는 변경되지 않음 (no-op)")
        void recoverStuckOnSentIsNoop() {
            Notification n = newSample();
            n.markProcessing("worker-1", NOW.plusMinutes(5));
            n.markSent(NOW.plusSeconds(1));

            n.recoverStuck();

            assertThat(n.getStatus()).isEqualTo(NotificationStatus.SENT);
        }

        @Test
        @DisplayName("재시도 중 nextAttemptAt이 null이면 IllegalArgumentException")
        void failedRetryRequiresNextAttempt() {
            Notification n = newSample();
            n.markProcessing("worker-1", NOW.plusMinutes(5));

            assertThatThrownBy(() -> n.markFailed("err", null))
                .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("최종 실패 시(deadLetter 전이)에는 nextAttemptAt 없어도 됨")
        void deadLetterAllowsNullNextAttempt() {
            Notification n = newSample();
            for (int i = 0; i < 4; i++) {
                n.markProcessing("worker-1", NOW.plusMinutes(5));
                n.markFailed("err", NOW.plusMinutes(1));
            }
            n.markProcessing("worker-1", NOW.plusMinutes(5));

            n.markFailed("final", null);

            assertThat(n.getStatus()).isEqualTo(NotificationStatus.DEAD_LETTER);
        }
    }

    @Nested
    @DisplayName("기타")
    class Misc {

        @Test
        @DisplayName("isLockExpired — lockedUntil == null이거나 과거면 true")
        void lockExpiry() {
            Notification n = newSample();
            assertThat(n.isLockExpired(NOW)).isTrue();

            n.markProcessing("w", NOW.plusMinutes(5));
            assertThat(n.isLockExpired(NOW.plusMinutes(1))).isFalse();
            assertThat(n.isLockExpired(NOW.plusMinutes(10))).isTrue();
        }

        @Test
        @DisplayName("markRead — 첫 호출에만 readAt 설정 (멱등)")
        void readIdempotent() {
            Notification n = newSample();

            n.markRead(NOW);
            LocalDateTime first = n.getReadAt();

            n.markRead(NOW.plusHours(1));
            assertThat(n.getReadAt()).isEqualTo(first);
        }

        @Test
        @DisplayName("resetForManualRetry — DEAD_LETTER에서만 허용, attemptCount 초기화 + audit 보존")
        void manualRetry() {
            Notification n = newSample();
            for (int i = 0; i < 5; i++) {
                n.markProcessing("w", NOW.plusMinutes(5));
                n.markFailed("err", NOW.plusMinutes(1));
            }
            assertThat(n.getStatus()).isEqualTo(NotificationStatus.DEAD_LETTER);

            LocalDateTime restoreTime = NOW.plusDays(1);
            n.resetForManualRetry(restoreTime, 1L);

            assertThat(n.getStatus()).isEqualTo(NotificationStatus.PENDING);
            assertThat(n.getAttemptCount()).isZero();
            assertThat(n.getNextAttemptAt()).isEqualTo(restoreTime);
            assertThat(n.getRestoredBy()).isEqualTo(1L);
            assertThat(n.getRestoredAt()).isEqualTo(restoreTime);
            assertThat(n.getRestoreCount()).isEqualTo(1);
            // lastError 는 보존
            assertThat(n.getLastError()).isEqualTo("err");
        }

        @Test
        @DisplayName("resetForManualRetry — 두 번째 부활 시 restoreCount 누적")
        void manualRetry_count_accumulates() {
            Notification n = newSample();
            // 첫 번째 사이클: 5번 실패 → DEAD_LETTER → 부활
            for (int i = 0; i < 5; i++) {
                n.markProcessing("w", NOW.plusMinutes(5));
                n.markFailed("err", NOW.plusMinutes(1));
            }
            n.resetForManualRetry(NOW.plusDays(1), 1L);

            // 두 번째 사이클: 다시 5번 실패 → DEAD_LETTER → 부활
            for (int i = 0; i < 5; i++) {
                n.markProcessing("w", NOW.plusDays(1).plusMinutes(5));
                n.markFailed("err2", NOW.plusDays(1).plusMinutes(1));
            }
            n.resetForManualRetry(NOW.plusDays(2), 2L);

            assertThat(n.getRestoreCount()).isEqualTo(2);
            assertThat(n.getRestoredBy()).isEqualTo(2L);  // 가장 최근 부활자
        }

        @Test
        @DisplayName("resetForManualRetry — PENDING에서는 거부")
        void manualRetryRejectsPending() {
            Notification n = newSample();
            assertThatThrownBy(() -> n.resetForManualRetry(NOW, 1L))
                .isInstanceOf(IllegalStateException.class);
        }

        @Test
        @DisplayName("resetForManualRetry — restoredBy null 거부")
        void manualRetry_rejects_null_restoredBy() {
            Notification n = newSample();
            for (int i = 0; i < 5; i++) {
                n.markProcessing("w", NOW.plusMinutes(5));
                n.markFailed("err", NOW.plusMinutes(1));
            }
            assertThatThrownBy(() -> n.resetForManualRetry(NOW.plusDays(1), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("restoredBy");
        }

        @Test
        @DisplayName("isTerminal — SENT/DEAD_LETTER만 종결")
        void terminalStatuses() {
            assertThat(NotificationStatus.PENDING.isTerminal()).isFalse();
            assertThat(NotificationStatus.PROCESSING.isTerminal()).isFalse();
            assertThat(NotificationStatus.SENT.isTerminal()).isTrue();
            assertThat(NotificationStatus.DEAD_LETTER.isTerminal()).isTrue();
        }
    }
}
