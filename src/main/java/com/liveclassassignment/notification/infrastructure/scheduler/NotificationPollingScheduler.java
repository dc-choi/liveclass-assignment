package com.liveclassassignment.notification.infrastructure.scheduler;

import com.liveclassassignment.notification.application.NotificationDispatcher;
import com.liveclassassignment.notification.application.NotificationProperties;
import com.liveclassassignment.notification.domain.NotificationRepository;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.task.TaskExecutor;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(
    prefix = "notification.worker",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = false
)
public class NotificationPollingScheduler {

    private static final Logger log = LoggerFactory.getLogger(NotificationPollingScheduler.class);

    private final NotificationRepository repository;
    private final NotificationDispatcher dispatcher;
    @Qualifier("notificationWorkerPool")
    private final TaskExecutor workerPool;
    private final NotificationProperties properties;
    private final Clock clock;

    @Scheduled(fixedDelayString = "${notification.worker.poll-interval-ms:1000}")
    public void poll() {
        LocalDateTime now = LocalDateTime.now(clock);
        List<Long> candidates = fetchCandidates(now);

        if (candidates.isEmpty()) {
            return;
        }

        log.debug("polling tick: {} candidates", candidates.size());
        for (Long id : candidates) {
            workerPool.execute(() -> safeDispatch(id));
        }
    }

    /**
     * 폴링 자체는 짧은 read-only 트랜잭션. 실제 발송/상태 전이는 워커 스레드의
     * Dispatcher가 별도 트랜잭션으로 처리한다.
     */
    @Transactional(readOnly = true)
    protected List<Long> fetchCandidates(LocalDateTime now) {
        return repository.findDispatchableIds(
            now,
            PageRequest.of(0, properties.worker().batchSize())
        );
    }

    private void safeDispatch(Long id) {
        try {
            dispatcher.dispatch(id);
        } catch (Throwable t) {
            // dispatch 자체는 throw하지 않게 설계되어 있으나, 방어선.
            // 워커 스레드 실종을 막기 위해 여기서 흡수.
            log.error("unexpected exception while dispatching notification {}", id, t);
        }
    }
}
