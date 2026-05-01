# 요구사항 해석 및 개선 의견

## 1. 요구사항 해석

원문(`docs/assignment.md`)의 다섯 가지 핵심 요건을 다음과 같이 해석했다.

### 1-1. "알림 처리 실패가 비즈니스 트랜잭션에 영향을 주어서는 안 됨. 단, 예외를 단순히 무시하는 방식이 아니어야 함"

→ 이 한 줄이 본 과제의 가장 중요한 신호. **swallow 금지**라는 명시적 단서가 있으므로, "try-catch + log"는 점수를 받지 못한다.

해석: 알림 발송과 비즈니스 트랜잭션을 **구조적으로 분리**해야 한다. 즉 등록 트랜잭션 자체가 발송 결과에 의존하지 않는 형태. 정석은 **outbox 패턴** — 비즈니스 트랜잭션은 알림 row INSERT만 하고 끝, 실제 발송은 별도 워커가 처리. 이 구조에서 발송 실패는 본질적으로 등록 트랜잭션을 롤백시킬 수 없다 (트랜잭션이 다르므로).

따라서 본 구현은:
- 등록은 outbox INSERT 1번 → 즉시 응답
- 발송은 별도 폴링 워커가 처리, 실패 시 재시도 / DEAD_LETTER 정책 적용
- 모든 실패 사유는 `last_error` 컬럼에 기록 (swallow 아님)

### 1-2. "재시도 가능"

→ 단순 즉시 재시도가 아니라 **백오프** 필요 (즉시 재시도는 외부 시스템에 부하). **지수 백오프**가 표준 — 처음엔 짧게, 회복 안 되면 점점 길게. 또한 **무한 재시도 금지** (영구 실패 알림이 큐를 막음).

따라서:
- `RetryPolicy` 인터페이스 + `ExponentialBackoffRetryPolicy` 구현체
- `max_attempts` 초과 시 DEAD_LETTER로 분리 보관, 운영자 수동 개입(`POST /admin/.../retry`)으로 부활 가능

### 1-3. "동일한 이벤트에 대해 알림이 중복 발송되면 안 됨. 동시에 같은 요청이 여러 번 들어오는 경우도 고려"

→ 두 단어가 핵심: **동일한 이벤트** + **동시**. 동시성을 고려하라는 명시.

해석:
- "이벤트"는 클라이언트의 도메인 개념. 서버가 정의할 수 없음 → 클라이언트가 이벤트 식별자를 제공해야 한다 (`dedupKey`).
- 동시성 보장은 응용 레이어 분기로는 불가능 (race condition). DB UNIQUE 제약이 유일한 정합성 수단.
- HTTP 시맨틱상 멱등 메서드는 PUT — 따라서 `PUT /api/v1/notifications/{dedupKey}` 채택.

검증: 30 스레드가 같은 dedupKey로 동시 등록 → 정확히 1건만 INSERT (`NotificationCommandServiceConcurrencyTest`).

### 1-4. "메시지 브로커 없이 구현하되, 운영 환경 전환 가능"

→ **현재는 인프라를 늘리지 마라, 그러나 미래는 막지 마라**. 두 제약을 동시에 만족하는 구조 = outbox + 폴링 워커.

- "현재": 인메모리 `BlockingQueue`, `@Async` + `ApplicationEvent` 같은 옵션은 모두 outbox에 비해 운영 안전성이 낮음. 채택 안 함.
- "미래": Kafka/SQS 도입 시 outbox는 그대로, 폴링 워커만 Debezium CDC + Producer로 교체하면 됨. Sender, Dispatcher는 그대로 재사용. 즉 미래로 가는 길이 막혀 있지 않다.

### 1-5. "처리 중 상태가 일정 시간 이상 지속되는 경우 복구 / 서버 재시작 후 미처리 알림 유실 없음 / 다중 인스턴스에서 중복 처리 금지"

이 세 줄은 운영 시나리오 신호.

- **처리 중 멈춤 복구**: lockTtl 만료 후 Reaper가 PENDING으로 회수. attemptCount는 증가시키지 않음 (스턱이 진짜 실패인지 판단 불가) → at-least-once 보장.
- **서버 재시작 유실 없음**: 모든 알림이 DB에 영속. 인메모리 큐 미사용 → 재시작 후 폴링이 자연스럽게 재개.
- **다중 인스턴스 중복 처리 금지**: DB CAS UPDATE 1줄로 해결. 영향 행 수가 1인 워커만 처리.

## 2. 개선하고 싶은 점 / 의견

본 과제 범위는 5일 + 핵심 평가 포인트에 집중하기 위해 의도적으로 단순화한 부분이 있다. 운영 시스템이라면 다음 보강이 필요하다.

### 2-1. 멀티 채널 추가 (FCM / APNs / SMS / Slack 등)

현재 `EMAIL`, `IN_APP` 두 채널만 있다. 실제 라이브클래스 서비스에서는 푸시 알림(FCM/APNs)이 인앱과 함께 가야 사용자 도달률이 높을 것. `NotificationSender` 인터페이스 그대로 재사용 가능 — 채널 enum 추가 + Sender 빈 추가만 필요. 단, "어떤 채널로 보낼지"는 사용자 환경설정(이메일 동의, 디바이스 토큰 보유 여부 등)에 따라 결정되므로 **채널 결정 정책**을 별도 도메인 서비스로 두는 게 좋다 (현재는 등록 측이 channel을 명시).

### 2-2. 알림 템플릿 관리

현재 `payload`(JSON) + `rendered_subject/body` 컬럼만 있고 실제 렌더링 단계는 없다. 운영에서는:

- `notification_template` 테이블 (`type`, `channel`, `subject_template`, `body_template`, `version`)
- 등록 시점에 템플릿 + payload로 렌더링 → `rendered_subject/body`에 보관 (템플릿이 바뀌어도 발송된 알림은 보존)
- 다국어 지원 (사용자 locale별 템플릿)

본 과제에서는 우선순위 낮춰 미구현. 도입 시 컬럼 / 인터페이스는 이미 준비되어 있다.

### 2-3. 모니터링과 알람

운영 시 가장 먼저 필요한 것:

- **DEAD_LETTER 카운트 임계치 알람** — DEAD_LETTER가 갑자기 늘면 외부 시스템 장애 또는 코드 회귀 신호
- **발송 지연 (createdAt → sentAt 분포)** — 워커 부하 지표
- **워커 큐 깊이** — `ThreadPoolTaskExecutor.getQueueSize()`
- **재시도 횟수 분포** — 일시 장애 빈도

Spring Boot Actuator + Micrometer로 손쉽게 노출 가능. 본 과제 범위 외라 미구현.

### 2-4. 어드민 API의 인증/권한

현재 `/api/v1/admin/...`는 별도 인증 없이 노출. 운영에서는:

- 별도 게이트웨이 + IP 화이트리스트 + RBAC, 또는
- M2M 토큰 + Spring Security `RequestMatcher`로 어드민 경로 분리

### 2-5. 사용자 알림 환경설정 (Preference)

현재 등록 측이 `channel`을 강제. 사용자가 "이메일은 받지 않겠다"고 설정한 경우 응답 측에서 무시되어야 한다:

- `user_notification_preference` 테이블
- 등록 시 `NotificationCommandService`가 `channel`을 사용자 preference와 교차 검증 — 거부 시 알림은 만들지 않거나 `IN_APP`으로 폴백

### 2-6. PII 보호와 감사

- `payload`/`rendered_body`에 사용자 개인정보가 들어갈 수 있으므로 보존 기간 정책 필요 (예: 90일 후 anonymize). 
- 발송 로그(누가, 언제, 무엇을) 감사 테이블 분리 — 현재는 `last_error`만.

### 2-7. SENT 알림의 보관 정책

장기적으로 SENT 알림이 누적되면 outbox 테이블이 커진다. 운영 데이터 규모에 따라:

- 월별 파티셔닝 (`PARTITION BY RANGE (created_at)`)
- 또는 SENT 90일 이상은 별도 archive 테이블로 옮기는 배치 작업

### 2-8. 발송 시간대 정책 (Quiet Hours)

사용자 입장에서 새벽 3시에 푸시 알림이 오는 건 좋지 않은 UX. 현재 `scheduled_at`을 활용한 일반화된 예약 발송은 가능하나, "사용자별 quiet hours"는 도메인 모델에 없다. 등록 측에서 조정하거나 Sender 어댑터에서 미루는 정책이 필요할 수 있다.

### 2-9. 멱등 키의 유효 기간

현재 `dedup_key`는 영구 보존. 1년 전과 같은 키로 재호출이 들어오면 1년 전의 알림이 반환된다. 운영에서는 멱등 키에도 TTL을 두고 (예: 24시간) 그 이후는 새 알림으로 간주하는 게 자연스럽다 — 다만 Stripe 등 산업 표준은 영구 보존을 택하므로 트레이드오프.

### 2-10. PUT 시맨틱과 REST 일관성

`PUT /notifications/{dedupKey}`는 시맨틱상 정확하지만, 클라이언트가 dedupKey를 모르는 단순 발송 케이스(예: 어드민 GUI에서 "지금 보내기")에서는 dedupKey 생성 책임이 부담일 수 있다. 그럴 땐 `POST` + 서버 자동 생성 dedup_key (UUID) 옵션을 별도 추가하는 것도 가능. 본 구현은 일관성을 위해 PUT만 노출.

## 3. 평가자에게 — 검토 시 주목해주실 만한 곳

- **`NotificationDispatcher.dispatch()`** (`src/main/java/.../application/NotificationDispatcher.java`): 트랜잭션 경계 분리. Phase 1 락 / Phase 2 외부 호출 / Phase 3 결과 반영을 별도 빈으로 쪼갠 이유.
- **`NotificationRepository.acquireLockCas` / `recoverStuckBefore`** : CAS UPDATE로 다중 인스턴스 락을 표현. `FOR UPDATE SKIP LOCKED`를 쓰지 않은 이유는 H2 호환 + 의도가 더 또렷.
- **`NotificationCommandServiceConcurrencyTest`**: 30 스레드 동시 등록으로 멱등성을 강제 검증.
- **`NotificationDispatcherTest.exactly_one_worker_processes_when_concurrent`**: 다중 워커 환경에서 정확히 한 번만 발송됨을 검증.
- **`EndToEndScenarioTest.crashed_worker_recovered_by_reaper_and_then_sent`**: 워커 사망 → reaper 회수 → 재발송의 운영 시나리오를 종단 간 검증.
- **`docs/plan.md`**: 구현 시작 전 사용자 승인을 받은 전체 설계. 결정 근거가 시간순으로 보존되어 있어 회고 추적이 쉬움.
