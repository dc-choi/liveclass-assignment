package com.liveclassassignment.notification.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.liveclassassignment.notification.application.dto.RegisterNotificationRequest;
import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationChannel;
import com.liveclassassignment.notification.domain.NotificationRepository;
import com.liveclassassignment.notification.domain.NotificationType;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest
class NotificationCommandServiceConcurrencyTest {

    @Autowired NotificationCommandService service;
    @Autowired NotificationRepository repository;

    @AfterEach
    void cleanup() {
        repository.deleteAll();
    }

    @Test
    @DisplayName("같은 dedupKey 동시 등록 — 1건만 INSERT, 모두 동일 ID 회수")
    void concurrent_register_with_same_dedup_key_inserts_one() throws Exception {
        int concurrency = 30;
        ExecutorService es = Executors.newFixedThreadPool(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(concurrency);

        AtomicInteger createdCount = new AtomicInteger();
        AtomicInteger existsCount = new AtomicInteger();
        AtomicInteger errorCount = new AtomicInteger();
        Set<Long> seenIds = ConcurrentHashMap.newKeySet();

        RegisterNotificationRequest req = new RegisterNotificationRequest(
            42L,
            NotificationType.ENROLLMENT_COMPLETED,
            NotificationChannel.EMAIL,
            null, null, null, null, null
        );

        String dedupKey = "concurrent-key-1";

        for (int i = 0; i < concurrency; i++) {
            final long callerId = 100 + i;
            es.submit(() -> {
                try {
                    start.await();
                    RegistrationResult r = service.register(dedupKey, callerId, req);
                    if (r.created()) {
                        createdCount.incrementAndGet();
                    } else {
                        existsCount.incrementAndGet();
                    }
                    seenIds.add(r.notification().getId());
                } catch (Exception e) {
                    errorCount.incrementAndGet();
                    e.printStackTrace();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        boolean finished = done.await(15, TimeUnit.SECONDS);
        es.shutdown();

        assertThat(finished).as("all tasks finished").isTrue();
        assertThat(errorCount.get()).as("no errors").isZero();
        assertThat(createdCount.get()).as("exactly one created").isEqualTo(1);
        assertThat(existsCount.get()).as("rest are duplicates").isEqualTo(concurrency - 1);
        assertThat(seenIds).as("all callers see the same id").hasSize(1);
        assertThat(repository.count()).as("only one row in DB").isEqualTo(1);
        // 최초 등록자(callerId)가 requested_by 로 보존되어야 한다.
        // 30 명 중 누가 첫 번째였는지는 비결정적이지만, 100~129 범위 안에 있어야 한다.
        Notification persisted = repository.findByDedupKey(dedupKey).orElseThrow();
        assertThat(persisted.getRequestedBy()).isBetween(100L, 100L + concurrency - 1);
    }

    @Test
    @DisplayName("서로 다른 dedupKey N개 — N건 각각 생성")
    void distinct_keys_create_distinct_rows() throws Exception {
        int n = 20;
        ExecutorService es = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(n);
        AtomicInteger createdCount = new AtomicInteger();

        RegisterNotificationRequest req = new RegisterNotificationRequest(
            42L,
            NotificationType.ENROLLMENT_COMPLETED,
            NotificationChannel.EMAIL,
            null, null, null, null, null
        );

        for (int i = 0; i < n; i++) {
            String key = "distinct-" + i;
            es.submit(() -> {
                try {
                    start.await();
                    RegistrationResult r = service.register(key, 7L, req);
                    if (r.created()) createdCount.incrementAndGet();
                } catch (Exception e) {
                    e.printStackTrace();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        done.await(15, TimeUnit.SECONDS);
        es.shutdown();

        assertThat(createdCount.get()).isEqualTo(n);
        assertThat(repository.count()).isEqualTo(n);
    }
}
