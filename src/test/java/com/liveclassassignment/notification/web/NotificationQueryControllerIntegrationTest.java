package com.liveclassassignment.notification.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationChannel;
import com.liveclassassignment.notification.domain.NotificationRepository;
import com.liveclassassignment.notification.domain.NotificationType;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@AutoConfigureMockMvc
class NotificationQueryControllerIntegrationTest {

    @Autowired MockMvc mockMvc;
    @Autowired NotificationRepository repository;
    @Autowired EntityManager em;
    @Autowired PlatformTransactionManager txManager;

    @AfterEach
    void cleanup() {
        repository.deleteAll();
    }

    private Notification persist(Long recipientId, String dedupKey, boolean read) {
        Notification n = Notification.newPending(
            recipientId,
            7L,
            NotificationType.ENROLLMENT_COMPLETED,
            NotificationChannel.IN_APP,
            "ENROLLMENT",
            777L,
            dedupKey,
            null,
            5,
            null,
            LocalDateTime.now()
        );
        if (read) {
            n.markRead(LocalDateTime.now());
        }
        return repository.saveAndFlush(n);
    }

    @Test
    @DisplayName("GET /{id} — 본인 알림 200")
    void get_own_notification_200() throws Exception {
        Notification n = persist(42L, "k-mine", false);

        mockMvc.perform(get("/api/v1/notifications/{id}", n.getId())
                .header("X-User-Id", "42"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(n.getId()))
            .andExpect(jsonPath("$.recipientId").value(42))
            .andExpect(jsonPath("$.dedupKey").value("k-mine"));
    }

    @Test
    @DisplayName("GET /{id} — 다른 사람 알림 404 (소유 숨김)")
    void get_others_notification_404() throws Exception {
        Notification n = persist(42L, "k-others", false);

        mockMvc.perform(get("/api/v1/notifications/{id}", n.getId())
                .header("X-User-Id", "999"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("NOTIFICATION_NOT_FOUND"));
    }

    @Test
    @DisplayName("GET /{id} — 존재하지 않는 ID 404")
    void get_missing_id_404() throws Exception {
        mockMvc.perform(get("/api/v1/notifications/{id}", 99999L)
                .header("X-User-Id", "1"))
            .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("GET 목록 — 본인 알림만 페이징")
    void list_paginated() throws Exception {
        for (int i = 0; i < 7; i++) {
            persist(42L, "mine-" + i, i % 2 == 0);
        }
        for (int i = 0; i < 3; i++) {
            persist(99L, "other-" + i, false);
        }

        mockMvc.perform(get("/api/v1/notifications")
                .header("X-User-Id", "42")
                .param("page", "0")
                .param("size", "5"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items.length()").value(5))
            .andExpect(jsonPath("$.totalElements").value(7))
            .andExpect(jsonPath("$.totalPages").value(2))
            .andExpect(jsonPath("$.hasNext").value(true));

        mockMvc.perform(get("/api/v1/notifications")
                .header("X-User-Id", "42")
                .param("page", "1")
                .param("size", "5"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items.length()").value(2))
            .andExpect(jsonPath("$.hasNext").value(false));
    }

    @Test
    @DisplayName("GET 목록 — read=true 필터 (읽은 알림만)")
    void list_filter_read_true() throws Exception {
        persist(42L, "k-1", true);
        persist(42L, "k-2", false);
        persist(42L, "k-3", true);

        mockMvc.perform(get("/api/v1/notifications")
                .header("X-User-Id", "42")
                .param("read", "true"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.totalElements").value(2));
    }

    @Test
    @DisplayName("GET 목록 — read=false 필터 (안읽은 알림만)")
    void list_filter_read_false() throws Exception {
        persist(42L, "k-1", true);
        persist(42L, "k-2", false);
        persist(42L, "k-3", false);

        mockMvc.perform(get("/api/v1/notifications")
                .header("X-User-Id", "42")
                .param("read", "false"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.totalElements").value(2));
    }

    @Test
    @DisplayName("GET 목록 — 잘못된 size (101) → 400")
    void list_invalid_size_400() throws Exception {
        mockMvc.perform(get("/api/v1/notifications")
                .header("X-User-Id", "42")
                .param("size", "200"))
            .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("페이징 sort 안정성 — 같은 createdAt 강제 후 페이지 누락/중복 없음 (id secondary key 효과 검증)")
    void pagination_sort_is_stable() throws Exception {
        // 10개 row 영속 후 createdAt 을 강제로 동일 시각으로 통일.
        // 이렇게 해야 secondary key (id) 가 없으면 페이지 간 비결정적 순서가 나오는
        // 진짜 문제 시나리오를 재현하고, id secondary key 로 안정 정렬되는지 검증한다.
        for (int i = 0; i < 10; i++) {
            persist(42L, "stable-" + i, false);
        }
        LocalDateTime fixed = LocalDateTime.of(2026, 5, 1, 10, 0, 0);
        new TransactionTemplate(txManager).executeWithoutResult(s ->
            em.createQuery("UPDATE Notification n SET n.createdAt = :ts " +
                           "WHERE n.dedupKey LIKE 'stable-%'")
                .setParameter("ts", fixed)
                .executeUpdate()
        );

        // page 0 size 4
        mockMvc.perform(get("/api/v1/notifications")
                .header("X-User-Id", "42")
                .param("page", "0")
                .param("size", "4"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items.length()").value(4))
            .andExpect(jsonPath("$.totalElements").value(10));

        // page 0/1/2 size 4 누적 → 정확히 10 개 id, 중복/누락 없음
        java.util.Set<Long> seenIds = new java.util.HashSet<>();
        for (int p = 0; p < 3; p++) {
            com.jayway.jsonpath.DocumentContext json = com.jayway.jsonpath.JsonPath.parse(
                mockMvc.perform(get("/api/v1/notifications")
                        .header("X-User-Id", "42")
                        .param("page", String.valueOf(p))
                        .param("size", "4"))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString()
            );
            java.util.List<Number> ids = json.read("$.items[*].id");
            for (Number id : ids) {
                assertThat(seenIds.add(id.longValue())).as("id %d 중복 노출", id).isTrue();
            }
        }
        assertThat(seenIds).hasSize(10);
    }

    @Test
    @DisplayName("등록 후 즉시 GET 단일 조회 가능")
    void put_then_get() throws Exception {
        mockMvc.perform(put("/api/v1/notifications/{key}", "after-put")
                .header("X-User-Id", "42")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    { "recipientId": 42, "type": "CLASS_D1", "channel": "IN_APP" }
                    """))
            .andExpect(status().isCreated());

        Notification persisted = repository.findByDedupKey("after-put").orElseThrow();
        mockMvc.perform(get("/api/v1/notifications/{id}", persisted.getId())
                .header("X-User-Id", "42"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.dedupKey").value("after-put"));
    }
}
