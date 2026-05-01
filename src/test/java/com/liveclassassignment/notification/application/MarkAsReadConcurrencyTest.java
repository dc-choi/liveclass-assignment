package com.liveclassassignment.notification.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationChannel;
import com.liveclassassignment.notification.domain.NotificationRepository;
import com.liveclassassignment.notification.domain.NotificationType;
import java.time.LocalDateTime;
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

/**
 * 명세 선택 구현: "여러 기기에서 동시에 읽음 처리 요청이 오면 어떻게 처리할 것인가?"
 *
 * 이전 dirty checking + @Version 방식은 동시 호출 시 한 트랜잭션이
 * OptimisticLockException → 클라이언트 500. 본 테스트는 CAS UPDATE 방식이
 * 100 스레드 동시 read 에서도 모두 정상 응답하는 것을 검증한다.
 */
@SpringBootTest
class MarkAsReadConcurrencyTest {

    @Autowired NotificationCommandService service;
    @Autowired NotificationRepository repository;

    @AfterEach
    void cleanup() {
        repository.deleteAll();
    }

    @Test
    @DisplayName("100 스레드 동시 markAsRead — 모두 정상 응답, OptimisticLockException 0회")
    void concurrent_mark_read_no_optimistic_lock() throws Exception {
        Notification n = Notification.newPending(
            42L, 7L, NotificationType.ENROLLMENT_COMPLETED, NotificationChannel.IN_APP,
            null, null, "concurrent-read", null, 5, null, LocalDateTime.now()
        );
        Notification persisted = repository.saveAndFlush(n);

        int concurrency = 100;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(concurrency);
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();

        for (int i = 0; i < concurrency; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    service.markAsRead(persisted.getId(), 42L);
                    ok.incrementAndGet();
                } catch (Throwable t) {
                    errors.incrementAndGet();
                    t.printStackTrace();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        boolean finished = done.await(15, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(finished).as("all tasks finished").isTrue();
        assertThat(errors.get()).as("no OptimisticLockException or other errors").isZero();
        assertThat(ok.get()).isEqualTo(concurrency);

        // 멱등 보장: readAt 은 한 번만 set 되고 그 값이 보존됨
        Notification reloaded = repository.findById(persisted.getId()).orElseThrow();
        assertThat(reloaded.getReadAt()).isNotNull();
    }

    @Test
    @DisplayName("다른 사용자 markAsRead 시도 — 404 NotificationNotFoundException")
    void other_user_mark_read_throws_not_found() {
        Notification n = Notification.newPending(
            42L, 7L, NotificationType.ENROLLMENT_COMPLETED, NotificationChannel.IN_APP,
            null, null, "owner-only-read", null, 5, null, LocalDateTime.now()
        );
        Notification persisted = repository.saveAndFlush(n);

        try {
            service.markAsRead(persisted.getId(), 999L);
            assertThat("should have thrown").isNull();
        } catch (com.liveclassassignment.notification.domain.NotificationNotFoundException expected) {
            // OK
        }

        // CAS 조건에 recipientId 검증이 있어 다른 사용자는 readAt 설정 못 함
        Notification reloaded = repository.findById(persisted.getId()).orElseThrow();
        assertThat(reloaded.getReadAt()).isNull();
    }
}
