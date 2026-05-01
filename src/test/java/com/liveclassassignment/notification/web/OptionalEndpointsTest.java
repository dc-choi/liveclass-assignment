package com.liveclassassignment.notification.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationChannel;
import com.liveclassassignment.notification.domain.NotificationRepository;
import com.liveclassassignment.notification.domain.NotificationStatus;
import com.liveclassassignment.notification.domain.NotificationType;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class OptionalEndpointsTest {

    @Autowired MockMvc mockMvc;
    @Autowired NotificationRepository repository;

    @AfterEach
    void cleanup() {
        repository.deleteAll();
    }

    private Notification persistInApp(Long recipientId, String dedupKey) {
        Notification n = Notification.newPending(
            recipientId, 7L, NotificationType.ENROLLMENT_COMPLETED, NotificationChannel.IN_APP,
            null, null, dedupKey, null, 5, null, LocalDateTime.now()
        );
        return repository.saveAndFlush(n);
    }

    private Notification persistDeadLetter(Long recipientId, String dedupKey) {
        Notification n = persistInApp(recipientId, dedupKey);
        // 5번 실패 시뮬레이션
        for (int i = 0; i < 5; i++) {
            n.markProcessing("w", LocalDateTime.now().plusMinutes(5));
            n.markFailed("permanent error", LocalDateTime.now().plusMinutes(1));
        }
        return repository.saveAndFlush(n);
    }

    @Test
    @DisplayName("PATCH /{id}/read — 첫 호출 시 readAt 설정, 이후 호출은 멱등")
    void mark_read_idempotent() throws Exception {
        Notification n = persistInApp(42L, "k-read");

        mockMvc.perform(patch("/api/v1/notifications/{id}/read", n.getId())
                .header("X-User-Id", "42"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(n.getId()))
            .andExpect(jsonPath("$.readAt").exists());

        Notification afterFirst = repository.findById(n.getId()).orElseThrow();
        LocalDateTime firstReadAt = afterFirst.getReadAt();
        assertThat(firstReadAt).isNotNull();

        // 두 번째 호출 — 200 + readAt 변경 없음 (멱등)
        mockMvc.perform(patch("/api/v1/notifications/{id}/read", n.getId())
                .header("X-User-Id", "42"))
            .andExpect(status().isOk());

        Notification afterSecond = repository.findById(n.getId()).orElseThrow();
        assertThat(afterSecond.getReadAt()).isEqualTo(firstReadAt);
    }

    @Test
    @DisplayName("PATCH /{id}/read — 다른 사용자 호출 시 404")
    void mark_read_others_404() throws Exception {
        Notification n = persistInApp(42L, "k-read-2");

        mockMvc.perform(patch("/api/v1/notifications/{id}/read", n.getId())
                .header("X-User-Id", "999"))
            .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("POST /admin/{id}/retry — DEAD_LETTER → PENDING + attemptCount 0 + audit 보존")
    void admin_retry_resets_count() throws Exception {
        Notification dead = persistDeadLetter(42L, "k-dead");
        assertThat(dead.getStatus()).isEqualTo(NotificationStatus.DEAD_LETTER);

        mockMvc.perform(post("/api/v1/admin/notifications/{id}/retry", dead.getId())
                .header("X-Admin-Id", "9001"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("PENDING"))
            .andExpect(jsonPath("$.attemptCount").value(0))
            .andExpect(jsonPath("$.restoredBy").value(9001))
            .andExpect(jsonPath("$.restoreCount").value(1));

        Notification reloaded = repository.findById(dead.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.PENDING);
        assertThat(reloaded.getAttemptCount()).isZero();
        assertThat(reloaded.getRestoredBy()).isEqualTo(9001L);
        assertThat(reloaded.getRestoredAt()).isNotNull();
        assertThat(reloaded.getRestoreCount()).isEqualTo(1);
        // lastError 는 보존 (직전 실패 사유 추적용)
        assertThat(reloaded.getLastError()).isEqualTo("permanent error");
    }

    @Test
    @DisplayName("POST /admin/{id}/retry — SENT 상태에는 거부 (409 Conflict)")
    void admin_retry_rejects_sent() throws Exception {
        Notification n = persistInApp(42L, "k-sent");
        // PROCESSING → SENT 로 강제 (직접 saveAndFlush)
        n.markProcessing("w", LocalDateTime.now().plusMinutes(5));
        n.markSent(LocalDateTime.now());
        Notification sent = repository.saveAndFlush(n);

        mockMvc.perform(post("/api/v1/admin/notifications/{id}/retry", sent.getId())
                .header("X-Admin-Id", "9001"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("INVALID_STATE"));
    }

    @Test
    @DisplayName("POST /admin/{id}/retry — PENDING 자원에는 멱등 응답 (이미 부활됐을 가능성)")
    void admin_retry_on_pending_is_idempotent() throws Exception {
        Notification pending = persistInApp(42L, "k-pending");

        // PENDING 자원에 retry 호출 — CAS 영향 0이지만 status=PENDING 이라 멱등 응답
        mockMvc.perform(post("/api/v1/admin/notifications/{id}/retry", pending.getId())
                .header("X-Admin-Id", "9001"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("PENDING"));

        // restoreCount 변경 없음 (CAS 영향 0)
        Notification reloaded = repository.findById(pending.getId()).orElseThrow();
        assertThat(reloaded.getRestoreCount()).isZero();
    }

    @Test
    @DisplayName("POST /admin/{id}/retry — X-Admin-Id 누락 시 400 MISSING_HEADER")
    void admin_retry_requires_admin_id_header() throws Exception {
        Notification dead = persistDeadLetter(42L, "k-no-header");

        mockMvc.perform(post("/api/v1/admin/notifications/{id}/retry", dead.getId()))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("MISSING_HEADER"));

        // 호출이 거부됐으므로 상태는 DEAD_LETTER 그대로
        Notification reloaded = repository.findById(dead.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.DEAD_LETTER);
        assertThat(reloaded.getRestoreCount()).isZero();
    }
}
