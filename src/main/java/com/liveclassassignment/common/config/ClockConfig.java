package com.liveclassassignment.common.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Clock 빈 — 모든 시각 결정의 단일 진입점.
 *
 * 시간대 정책: systemDefaultZone() 사용. 이는 OS/컨테이너 TZ 를 따른다는 의미.
 * 운영에서는 컨테이너 TZ=UTC 강제(`docker run -e TZ=UTC` 또는 K8s pod env)
 * 권장 — 그러면 hibernate.jdbc.time_zone=UTC 와 LocalDateTime.now(clock) 가
 * 모두 UTC 시각으로 일치한다.
 *
 * systemUTC() 를 직접 사용하지 않는 이유: 테스트 환경의 LocalDateTime.now()
 * (Clock 안 거치는 직접 호출) 와의 시각 차이로 시간 비교 테스트가 깨질 수
 * 있음. 모든 LocalDateTime.now() 호출을 Clock 기반으로 통일하는 건 변경 범위가
 * 커서 운영 가이드(TZ=UTC 강제)로 갈음.
 */
@Configuration
public class ClockConfig {

    @Bean
    public Clock systemClock() {
        return Clock.systemDefaultZone();
    }
}
