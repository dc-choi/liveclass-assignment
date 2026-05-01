package com.liveclassassignment.notification.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.dao.DataIntegrityViolationException;

@DataJpaTest
class NotificationRepositoryTest {

    @Autowired
    NotificationRepository repository;

    private Notification sample(String dedupKey) {
        return Notification.newPending(
            42L,
            7L,
            NotificationType.ENROLLMENT_COMPLETED,
            NotificationChannel.EMAIL,
            "ENROLLMENT",
            123L,
            dedupKey,
            null,
            5,
            null,
            LocalDateTime.now()
        );
    }

    @Test
    void save_and_findByDedupKey() {
        Notification saved = repository.save(sample("k-1"));

        assertThat(repository.findByDedupKey("k-1")).contains(saved);
        assertThat(repository.existsByDedupKey("k-1")).isTrue();
        assertThat(repository.existsByDedupKey("k-other")).isFalse();
    }

    @Test
    void unique_constraint_on_dedup_key_blocks_duplicates() {
        repository.saveAndFlush(sample("dup-key"));

        assertThatThrownBy(() -> repository.saveAndFlush(sample("dup-key")))
            .isInstanceOf(DataIntegrityViolationException.class);
    }
}
