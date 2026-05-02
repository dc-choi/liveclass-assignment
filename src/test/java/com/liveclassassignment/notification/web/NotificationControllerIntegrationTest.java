package com.liveclassassignment.notification.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.liveclassassignment.notification.domain.NotificationRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest
@AutoConfigureMockMvc
class NotificationControllerIntegrationTest {

    @Autowired MockMvc mockMvc;
    @Autowired NotificationRepository repository;

    @AfterEach
    void cleanup() {
        repository.deleteAll();
    }

    @Test
    @DisplayName("PUT — 새 dedupKey 등록 시 201 + PENDING + 호출자 ID 가 requestedBy 로 보존")
    void put_creates_returns_201() throws Exception {
        mockMvc.perform(put("/api/v1/notifications/{key}", "enrollment-completed:42:e-1")
                .header("X-User-Id", "7")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "recipientId": 42,
                      "type": "ENROLLMENT_COMPLETED",
                      "channel": "EMAIL",
                      "referenceType": "ENROLLMENT",
                      "referenceId": 999,
                      "payload": "{}"
                    }
                    """))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.dedupKey").value("enrollment-completed:42:e-1"))
            .andExpect(jsonPath("$.recipientId").value(42))
            .andExpect(jsonPath("$.requestedBy").value(7))
            .andExpect(jsonPath("$.type").value("ENROLLMENT_COMPLETED"))
            .andExpect(jsonPath("$.channel").value("EMAIL"))
            .andExpect(jsonPath("$.status").value("PENDING"))
            .andExpect(jsonPath("$.attemptCount").value(0))
            .andExpect(jsonPath("$.maxAttempts").value(5));

        // DB 영속 검증: 호출자(7) != 수신자(42) 가 분리 보존되어야 함
        com.liveclassassignment.notification.domain.Notification persisted =
            repository.findByDedupKey("enrollment-completed:42:e-1").orElseThrow();
        assertThat(persisted.getRequestedBy()).isEqualTo(7L);
        assertThat(persisted.getRecipientId()).isEqualTo(42L);
    }

    @Test
    @DisplayName("PUT — 동일 dedupKey 재호출 시 호출자가 달라도 최초 등록자(requestedBy) 보존")
    void put_repeated_preserves_first_requester() throws Exception {
        mockMvc.perform(put("/api/v1/notifications/{key}", "first-wins")
                .header("X-User-Id", "111")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    { "recipientId": 42, "type": "ENROLLMENT_COMPLETED", "channel": "EMAIL" }
                    """))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.requestedBy").value(111));

        // 두 번째 호출자는 999이지만, 멱등 응답으로 첫 호출자가 그대로 반환되어야 함
        mockMvc.perform(put("/api/v1/notifications/{key}", "first-wins")
                .header("X-User-Id", "999")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    { "recipientId": 42, "type": "ENROLLMENT_COMPLETED", "channel": "EMAIL" }
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.requestedBy").value(111));
    }

    @Test
    @DisplayName("PUT — 동일 dedupKey 재호출 시 200 + 동일 ID, 본문 변경 무시(불변)")
    void put_repeated_returns_200_same_id() throws Exception {
        String key = "k-once";
        MvcResult first = mockMvc.perform(put("/api/v1/notifications/{key}", key)
                .header("X-User-Id", "7")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    { "recipientId": 42, "type": "ENROLLMENT_COMPLETED", "channel": "EMAIL" }
                    """))
            .andExpect(status().isCreated())
            .andReturn();

        String firstBody = first.getResponse().getContentAsString();
        long firstId = extractId(firstBody);

        mockMvc.perform(put("/api/v1/notifications/{key}", key)
                .header("X-User-Id", "7")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    { "recipientId": 999, "type": "PAYMENT_CONFIRMED", "channel": "IN_APP" }
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(firstId))
            .andExpect(jsonPath("$.recipientId").value(42))
            .andExpect(jsonPath("$.type").value("ENROLLMENT_COMPLETED"))
            .andExpect(jsonPath("$.channel").value("EMAIL"));
    }

    @Test
    @DisplayName("X-User-Id 헤더 누락 — 400")
    void missing_header_returns_400() throws Exception {
        mockMvc.perform(put("/api/v1/notifications/{key}", "k-2")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    { "recipientId": 42, "type": "ENROLLMENT_COMPLETED", "channel": "EMAIL" }
                    """))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("MISSING_HEADER"));
    }

    @Test
    @DisplayName("X-User-Id 헤더 비숫자 — 400 TYPE_MISMATCH")
    void non_numeric_header_returns_400() throws Exception {
        mockMvc.perform(put("/api/v1/notifications/{key}", "k-bad-header")
                .header("X-User-Id", "not-a-number")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    { "recipientId": 42, "type": "ENROLLMENT_COMPLETED", "channel": "EMAIL" }
                    """))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("TYPE_MISMATCH"));
    }

    @Test
    @DisplayName("필수 필드 누락 — 400 + fieldErrors")
    void validation_failure_returns_400() throws Exception {
        mockMvc.perform(put("/api/v1/notifications/{key}", "k-3")
                .header("X-User-Id", "7")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    { "recipientId": 42 }
                    """))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
            .andExpect(jsonPath("$.fieldErrors.length()").value(2));

        assertThat(repository.count()).isZero();
    }

    @Test
    @DisplayName("dedupKey 256자 초과 — 400 ILLEGAL_ARGUMENT (DB 제약 도달 전 사전 차단)")
    void dedup_key_too_long_returns_400() throws Exception {
        String tooLong = "x".repeat(256);
        mockMvc.perform(put("/api/v1/notifications/{key}", tooLong)
                .header("X-User-Id", "7")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    { "recipientId": 42, "type": "ENROLLMENT_COMPLETED", "channel": "EMAIL" }
                    """))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("ILLEGAL_ARGUMENT"));

        assertThat(repository.count()).as("DB INSERT 시도되지 않음").isZero();
    }

    @Test
    @DisplayName("maxAttempts 0 이하 — 400")
    void invalid_max_attempts_400() throws Exception {
        mockMvc.perform(put("/api/v1/notifications/{key}", "k-4")
                .header("X-User-Id", "7")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "recipientId": 42,
                      "type": "ENROLLMENT_COMPLETED",
                      "channel": "EMAIL",
                      "maxAttempts": 0
                    }
                    """))
            .andExpect(status().isBadRequest());
    }

    private long extractId(String body) {
        int idx = body.indexOf("\"id\":");
        if (idx < 0) throw new IllegalStateException("no id in body: " + body);
        int start = idx + 5;
        int end = start;
        while (end < body.length() && (Character.isDigit(body.charAt(end)) || body.charAt(end) == ' ')) {
            end++;
        }
        return Long.parseLong(body.substring(start, end).trim());
    }
}
