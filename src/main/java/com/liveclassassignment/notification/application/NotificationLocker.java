package com.liveclassassignment.notification.application;

import com.liveclassassignment.notification.domain.NotificationRepository;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
public class NotificationLocker {

    private final NotificationRepository repository;

    /**
     * 짧은 트랜잭션에서 CAS UPDATE만 실행. 외부 I/O(Sender)는 이 안에 들어와서는 안 된다.
     * @return 락 획득 성공 여부
     */
    @Transactional
    public boolean tryAcquire(Long id, String workerId, LocalDateTime lockUntil, LocalDateTime now) {
        return repository.acquireLockCas(id, workerId, lockUntil, now) == 1;
    }
}
