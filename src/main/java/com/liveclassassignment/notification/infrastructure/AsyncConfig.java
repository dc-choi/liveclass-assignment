package com.liveclassassignment.notification.infrastructure;

import java.util.concurrent.ThreadPoolExecutor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * 워커 풀 + 스케줄링은 worker.enabled=true 일 때만 활성화. 비활성 시 풀 빈도
 * 등록되지 않아 메모리 절약 + 의도된 동작이 명시적이 된다 (빈이 있는데 작업이
 * 안 도는 게 아니라, 빈 자체가 없음).
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(
    prefix = "notification.worker",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = false
)
public class AsyncConfig {

    @Bean(name = "notificationWorkerPool", destroyMethod = "shutdown")
    public ThreadPoolTaskExecutor notificationWorkerPool() {
        ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor();
        pool.setCorePoolSize(4);
        pool.setMaxPoolSize(8);
        pool.setQueueCapacity(100);
        pool.setThreadNamePrefix("notif-worker-");
        // 큐가 차면 호출자(폴링 스레드)가 직접 실행 — 자연스러운 백프레셔
        pool.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        pool.setWaitForTasksToCompleteOnShutdown(true);
        pool.setAwaitTerminationSeconds(30);
        pool.initialize();
        return pool;
    }
}
