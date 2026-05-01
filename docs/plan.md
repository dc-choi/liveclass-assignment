# BE-C 알림 발송 시스템 — 구현 플랜

## Context

라이브클래스 채용 과제 BE-C(알림 발송 시스템) 구현. 빈 Spring Boot 4.0.6 + Java 21 + JPA + H2 스캐폴드 위에서 시작한다. 5일 안에 제출하며, 채점 포인트는 **상태 전이 설계, 멱등성, 재시도, 비동기 처리, 다중 인스턴스 운영 시나리오**에 집중되어 있다 (단순 CRUD가 아님). 본 플랜은 전체 설계와 마일스톤 단위 구현 순서를 정리하고, 사용자 요구대로 **각 마일스톤이 끝나면 단일 커밋**한다.

본 과제의 평가 핵심은 두 가지로 읽힌다:
1. "비즈니스 트랜잭션과 알림 발송의 결합도"를 어떻게 끊는가 — 단순히 `try-catch`로 무시하면 감점
2. "운영 환경으로 전환 가능한 구조" — 메시지 브로커 없이 만들되, 나중에 Kafka/SQS로 옮길 수 있어야 함

이 두 요건을 동시에 만족하는 정석은 **Outbox 패턴 + 폴링 워커**다. 본 플랜은 그 길을 채택한다.

---

## 핵심 설계 결정

### 1. 비동기 처리 구조: Outbox + Polling Worker

| 옵션 | 채택 여부 | 사유 |
|---|---|---|
| **Outbox(DB) + @Scheduled 폴링 워커** | ✅ | 비즈니스 트랜잭션과 같은 DB에 INSERT만 하면 끝 → 트랜잭션 정합성. 서버 재시작 시 유실 없음. 다중 인스턴스에서 DB 락으로 분배. Kafka 전환 시 Producer로 교체 또는 Debezium CDC 도입 가능. |
| Spring `ApplicationEvent` + `@Async` | ❌ | 인메모리 → 재시작 유실. 다중 인스턴스 분배 불가. 결국 outbox 필요. |
| `BlockingQueue` 직접 구현 | ❌ | 위와 동일한 한계. |

**API 흐름**: 컨트롤러는 `Notification` row를 `PENDING`으로 INSERT만 하고 즉시 응답. 발송은 별도 워커 스레드 풀이 폴링.

### 2. 도메인 상태 전이

```
                     ┌──── retry (next_attempt_at)
                     ▼
PENDING ──pick──► PROCESSING ──ok──► SENT
   │                   │
   │                   └──fail──► (attempt_count + 1)
   │                                │
   │                                ├─ < max → PENDING (next_attempt_at = backoff)
   │                                └─ ≥ max → DEAD_LETTER
   │
   └──reaper(stuck>5m)── PROCESSING → PENDING (재처리)
```

- `PENDING`: 발송 대기 (등록 직후 또는 재시도 큐)
- `PROCESSING`: 워커가 픽업하여 발송 시도 중 (lock 보유)
- `SENT`: 발송 성공 — 종결
- `DEAD_LETTER`: 최대 재시도 초과 — 종결, 수동 개입 대상
- `CANCELED` (선택): 예약 발송 취소 시

### 3. 멱등성 (중복 발송 방지)

DB UNIQUE 제약으로 강제. 애플리케이션 분기 검사는 동시성 취약 → DB가 책임지게 한다.

- 컬럼: `dedup_key VARCHAR UNIQUE NOT NULL`
- **클라이언트가 직접 dedupKey를 결정**하고 URL path로 전달 (`PUT /api/v1/notifications/{dedupKey}`)
  - 권장 형식: `{type}:{recipientId}:{eventId}` (예: `enrollment-completed:42:e-12345`)
  - 의미는 클라이언트가 안다. 서버는 키 생성 규칙에 관여하지 않는다.
- INSERT 시 `DataIntegrityViolationException` → 기존 row 조회해서 그 ID 응답 (200 OK)
  - 즉 PUT 시맨틱: 동일 키 재호출 시 본문 무시(불변), 기존 리소스 반환
  - 첫 호출은 201 Created, 이후 호출은 200 OK
- 동일 이벤트 동시 N요청 → 1건만 INSERT, N-1은 기존 ID 회수
- 산업 표준 대안인 `POST + Idempotency-Key` 헤더(Stripe 스타일)도 정당하나, REST 시맨틱이 더 또렷한 PUT을 채택

### 4. 다중 인스턴스 락 (DB CAS)

H2는 `FOR UPDATE SKIP LOCKED`가 제한적. 따라서 **조건부 UPDATE (Compare-And-Set)** 패턴으로 락을 얻는다.

```sql
UPDATE notification
SET status='PROCESSING', locked_by=?, locked_until=?, version=version+1
WHERE id=? AND status='PENDING' AND next_attempt_at<=NOW() AND version=?
```

- 영향 행 수 = 1 → 락 획득
- 영향 행 수 = 0 → 다른 워커가 가져감, skip
- `@Version` 기반 낙관적 락 사용 (JPA `OptimisticLockException`을 노출하지 않고 row count로 판단)
- 폴링은 `WHERE status IN ('PENDING') AND next_attempt_at<=NOW()` 또는 stuck 회수용 `status='PROCESSING' AND locked_until<NOW()` 두 쿼리로 구성

### 5. 재시도 정책

- `max_attempts`: 5 (config)
- 백오프: 지수 — `1m, 5m, 15m, 1h, 6h` (배열로 정의, 초과 인덱스는 마지막 값 클램프)
- 실패 시 기록: `last_error`, `attempt_count`, `next_attempt_at`
- 최종 실패: `DEAD_LETTER`로 전이, `last_error` 유지

### 6. Stuck Reaper

별도 `@Scheduled` 작업이 1분마다:
```sql
UPDATE notification
SET status='PENDING', locked_by=NULL, locked_until=NULL
WHERE status='PROCESSING' AND locked_until < NOW()
```
- 워커 락은 `now + 5분` 까지 유효 → 5분 안에 끝나지 않거나 워커가 죽으면 reaper가 회수
- `attempt_count`는 **증가시키지 않는다** (실패가 아니라 워커 사망일 수 있음 → 관용적)
  - 실제 운영에선 stuck recovery vs failure를 구분하기 어려우므로 정책을 README에 명시

### 7. 채널 추상화

```java
public interface NotificationSender {
    NotificationChannel channel();
    void send(Notification notification);  // 실패 시 throw
}
```
- `EmailSender`: 로그 출력 + 환경변수 `notification.mock.email.failure-rate`로 의도적 실패 시뮬레이션
- `InAppSender`: 인앱은 별도 외부 호출 없음 → DB의 row 자체가 인박스. status를 SENT로 마킹만 하고 종료. (외부 푸시(FCM/APNs)로 확장될 자리는 어댑터로 대체 가능하게 둔다)
- `NotificationDispatcher`가 `Map<Channel, Sender>`에서 라우팅

### 8. 운영 환경 전환 경로 (README에 명시)

- **Kafka 도입 시**: `NotificationCommandService`는 그대로 유지, 폴링 워커 → Kafka Producer + Outbox CDC(Debezium)로 교체. Sender 인터페이스 그대로 재사용.
- **외부 SMTP/SES 도입 시**: `EmailSender` 구현체만 교체, 인터페이스 동일.
- **Redis 분산 락 옵션**: 현 구현은 DB CAS만으로도 충분. Redis 도입 시 `LockProvider` 인터페이스 도입 필요 — 현 단계에선 over-engineering으로 판단, 도입 안 함.

---

## 도메인 모델

### `notification` 테이블

| 컬럼 | 타입 | 설명 |
|---|---|---|
| `id` | BIGINT PK | |
| `recipient_id` | BIGINT NOT NULL | 수신자 ID (외부 도메인) |
| `type` | VARCHAR NOT NULL | `ENROLLMENT_COMPLETED`, `PAYMENT_CONFIRMED`, `CLASS_D1`, `CANCELLATION` 등 enum |
| `channel` | VARCHAR NOT NULL | `EMAIL` / `IN_APP` enum |
| `reference_type` | VARCHAR | 참조 도메인 (예: `ENROLLMENT`) — nullable |
| `reference_id` | BIGINT | 참조 ID — nullable |
| `dedup_key` | VARCHAR(255) UNIQUE NOT NULL | 멱등성 키 |
| `payload` | TEXT | 렌더링 전 데이터(JSON 문자열) — 템플릿이 사용 |
| `rendered_subject` | VARCHAR | 템플릿 적용 결과(이메일용), nullable |
| `rendered_body` | TEXT | 템플릿 적용 결과 |
| `status` | VARCHAR NOT NULL | enum |
| `attempt_count` | INT NOT NULL DEFAULT 0 | |
| `max_attempts` | INT NOT NULL DEFAULT 5 | |
| `next_attempt_at` | TIMESTAMP NOT NULL | 폴링 픽업 기준 |
| `scheduled_at` | TIMESTAMP | 예약 발송 (선택 구현) — `next_attempt_at`과 동일 컬럼으로 대체 가능 |
| `last_error` | VARCHAR(1000) | 최근 실패 사유 |
| `locked_by` | VARCHAR(64) | 락 보유 워커 ID (`hostname:pid`) |
| `locked_until` | TIMESTAMP | 락 만료 |
| `read_at` | TIMESTAMP | 인앱 읽음 처리 (선택) |
| `version` | BIGINT NOT NULL | `@Version` 낙관적 락 |
| `created_at` / `updated_at` / `sent_at` | TIMESTAMP | 감사 |

인덱스:
- `(status, next_attempt_at)` — 폴링 핫패스
- `(recipient_id, created_at DESC)` — 사용자 목록 조회
- `dedup_key` UNIQUE

### `notification_template` (선택 구현)

| 컬럼 | 타입 | 설명 |
|---|---|---|
| `id` | BIGINT PK | |
| `type` | VARCHAR | |
| `channel` | VARCHAR | |
| `subject_template` | VARCHAR | Mustache/`{var}` |
| `body_template` | TEXT | |
| `(type, channel)` UNIQUE | | |

---

## API 명세 (요약)

| Method | Path | 설명 | 응답 |
|---|---|---|---|
| **PUT** | `/api/v1/notifications/{dedupKey}` | 발송 요청 등록 (멱등 — 클라이언트가 dedupKey 결정) | 첫 등록: 201, 동일 키 재호출: 200 + 기존 리소스 |
| GET | `/api/v1/notifications/{id}` | 단일 알림 상태 조회 (id = 서버 부여 PK) | 200 |
| GET | `/api/v1/notifications?recipientId={}&read={}&page&size` | 사용자 알림 목록 (페이징) | 200 |
| PATCH | `/api/v1/notifications/{id}/read` | 읽음 처리 (선택) — 바디에 `recipientId` 포함하여 소유자 검증 | 200 |
| POST | `/api/v1/admin/notifications/{id}/retry` | DEAD_LETTER 수동 재시도 (선택) | 200 |

**인증/식별자 처리 방식**: `X-User-Id` 헤더로 호출자 ID 전달 (과제 허용 범위, 간략 처리).
- `X-User-Id`는 **API 호출자**의 ID를 의미한다. 알림의 **수신자(recipient)**와는 다를 수 있다.
  - 예: 시스템 어드민(`X-User-Id: 1`)이 일반 사용자(`recipientId: 42`)에게 알림 등록
- 등록 API: `X-User-Id`(호출자) + 바디의 `recipientId`(수신자) — 둘은 다를 수 있음
- 단일 조회: `X-User-Id` == `recipient_id`인 경우만 허용 (404 또는 403)
- 목록 조회: `X-User-Id`를 필터로 사용 (별도 `recipientId` 쿼리 불필요, 또는 일치 검증)
- 읽음 처리: `X-User-Id` == 알림의 `recipient_id`인 경우만 허용
- 추후 JWT 도입 시: `X-User-Id` 헤더 → `Authorization: Bearer ...` + `@AuthenticationPrincipal`로 자연스럽게 교체 가능

---

## 패키지 구조

```
com.liveclassassignment
├── notification
│   ├── domain
│   │   ├── Notification.java           (Entity, 상태 전이 메서드 포함)
│   │   ├── NotificationStatus.java
│   │   ├── NotificationChannel.java
│   │   ├── NotificationType.java
│   │   ├── NotificationRepository.java (JpaRepository)
│   │   └── DedupKey.java               (값 객체)
│   ├── application
│   │   ├── NotificationCommandService.java   (등록 — 멱등 분기)
│   │   ├── NotificationQueryService.java     (조회)
│   │   ├── NotificationDispatcher.java       (워커가 호출 — 발송/상태 전이)
│   │   ├── RetryPolicy.java                  (백오프 계산)
│   │   └── dto/ (Request/Response)
│   ├── infrastructure
│   │   ├── sender
│   │   │   ├── NotificationSender.java       (interface)
│   │   │   ├── EmailSender.java              (Mock)
│   │   │   └── InAppSender.java              (Mock)
│   │   ├── scheduler
│   │   │   ├── NotificationPollingScheduler.java   (@Scheduled)
│   │   │   └── StuckNotificationReaper.java        (@Scheduled)
│   │   └── WorkerIdentity.java               (hostname:pid)
│   └── web
│       ├── NotificationController.java
│       └── AdminNotificationController.java
└── common
    ├── config/AsyncConfig.java                (ThreadPoolTaskExecutor)
    └── config/SchedulingConfig.java
```

---

## 마일스톤 (각 단계 종료 시 단일 커밋)

> 각 마일스톤은 자체적으로 빌드/테스트가 통과하는 상태로 종료한다.

### M1. 도메인 모델 + Repository + 스키마 검증
- 엔티티/Enum/Repository 작성
- `application.yaml`에 H2 + JPA + DDL 자동 생성 + H2 콘솔 활성화
- `build.gradle` starter 검증 (4.0.6 명명규칙 빌드 확인) — 안 되면 starter 이름 보정
- `Notification` 도메인 메서드: `markProcessing(workerId, ttl)`, `markSent(now)`, `markFailed(err, retryPolicy, now)`, `recoverStuck()`
- 단위 테스트: 상태 전이 (성공/실패/재시도 한도 초과 → DEAD_LETTER)
- **커밋**: `feat(notification): add domain model and state-transition logic`

### M2. 등록 API + 멱등성
- `NotificationCommandService.register(dedupKey, request)` — `dedup_key` UNIQUE 충돌 처리
- `PUT /api/v1/notifications/{dedupKey}` 컨트롤러 + DTO + Validation
  - 첫 등록: 201 Created, 동일 키 재호출: 200 OK (기존 리소스, 본문 변경 무시 — 알림은 불변 자원)
- 통합 테스트:
  - 동일 dedupKey 동시 N개 요청 → 1건만 생성, 모두 동일 ID 반환 (멀티스레드 시뮬레이션)
  - 서로 다른 dedupKey N개 → N건 각각 생성
  - 같은 dedupKey + 다른 본문 → 기존 본문 유지, 200 OK
- **커밋**: `feat(notification): add registration API with idempotency`

### M3. 조회 API
- `GET /api/v1/notifications/{id}`
- `GET /api/v1/notifications?recipientId&read&page&size`
- 통합 테스트: 페이징/필터 검증
- **커밋**: `feat(notification): add status and list query APIs`

### M4. 채널 Sender 추상화 + Mock 구현체
- `NotificationSender` 인터페이스
- `EmailSender` (로그 출력, 의도적 실패 비율 설정 가능)
- `InAppSender` (no-op + SENT 마킹)
- 단위 테스트: 채널 라우팅
- **커밋**: `feat(notification): add channel sender abstraction with mock implementations`

### M5. Dispatcher + RetryPolicy
- `NotificationDispatcher.dispatch(notification)`:
  - 락 획득 (CAS UPDATE) → Sender 호출 → 결과 반영 (SENT or 재스케줄 or DEAD_LETTER)
- `RetryPolicy`: `nextAttemptAt(attemptCount)` — 지수 백오프
- 단위 + 통합 테스트:
  - 첫 시도 성공
  - N번 실패 후 성공
  - max 초과 → DEAD_LETTER
  - 락 충돌 시 dispatch 실패하지 않고 skip
- **커밋**: `feat(notification): add dispatcher with retry policy`

### M6. Polling Worker (@Scheduled)
- `NotificationPollingScheduler`: 1초(설정 가능) 주기로 `PENDING && next_attempt_at<=NOW()` 후보 N개 픽업 → 각 후보를 `Dispatcher`로 위임
- `AsyncConfig`: `ThreadPoolTaskExecutor` (워커 풀)
- 통합 테스트:
  - 등록된 알림이 일정 시간 내 SENT로 전이 (Awaitility)
  - 동시에 여러 워커 스레드 → 한 알림은 정확히 한 워커만 처리
- **커밋**: `feat(notification): add polling worker for async dispatch`

### M7. Stuck Reaper + 운영 시나리오
- `StuckNotificationReaper`: 60초 주기, `PROCESSING && locked_until<NOW()` → `PENDING` 회수 (attempt_count 유지)
- 통합 테스트:
  - PROCESSING 상태로 5분 이상 머문 row → reaper가 PENDING 복귀 → 다시 발송
  - 워커 강제 종료 시뮬레이션
- 다중 인스턴스 시뮬레이션 테스트 (스레드 풀 2개 = 인스턴스 2개)
- **커밋**: `feat(notification): add stuck reaper for crash recovery`

### M8. (선택) 추가 구현 — 시간 여유 시
- 읽음 처리 (`PATCH /read`, 멱등 — `read_at IS NULL`인 경우만 SET)
- DEAD_LETTER 수동 재시도 (`POST /admin/.../retry` — 정책: 재시도 횟수 0으로 리셋, 사유 README 명시)
- 알림 템플릿 (`notification_template` + 단순 변수 치환)
- 발송 예약 (`scheduled_at` 활용)
- **커밋**: `feat(notification): add optional features (read/retry/template/schedule)`
- 옵션이라 시간 부족 시 일부만 포함하고 미구현 항목은 README에 명시

### M9. 문서화 마무리
- `README.md` (템플릿 항목 모두 채움)
- `docs/architecture.md` — 비동기 처리 구조, 시퀀스 다이어그램(텍스트 아스키), 재시도 정책
- `docs/api.md` — 샘플 요청/응답 (curl)
- `docs/erd.md` — 스키마 설명
- `docs/decisions.md` — 요구사항 해석/개선 의견
- **커밋**: `docs: add README and architecture documentation`

---

## 검증 (Verification)

각 마일스톤 종료 시:

```bash
./gradlew test
./gradlew bootRun  # 수동 smoke
```

종합 시나리오 통합 테스트 (M7 시점에 추가):
1. 알림 5건 등록 (서로 다른 dedup_key) → 모두 SENT
2. 동일 dedup_key 동시 50건 등록 → 1건만 INSERT, 모두 동일 ID 응답
3. 항상 실패하는 type 등록 → 5회 재시도 후 DEAD_LETTER
4. 워커가 PROCESSING 잡고 죽은 시나리오 (락만 놓고 status 그대로) → reaper가 5분 후 회수 → 발송
5. 두 워커 스레드 동시 폴링 → 동일 알림 1건만 처리

---

## 합리적 가정 (README에 명시 예정)

- 인증은 `X-User-Id` 헤더로 호출자 ID를 전달하는 방식으로 간략화 (과제 허용 범위). 호출자와 수신자는 다를 수 있다.
- 멱등 키는 클라이언트가 결정해 PUT path로 전달한다. (서버가 자동 생성하지 않음 — 자동 생성은 키 정의 책임이 모호해지고, 의미 변경 시 동시성 안전성이 깨질 수 있음)
- DB는 H2 인메모리. CAS 패턴은 H2/MySQL/PostgreSQL 모두 호환되도록 작성 (FOR UPDATE SKIP LOCKED 미사용)
- 폴링 주기 1초 / 락 TTL 5분 / Reaper 60초 — 모두 `application.yaml`에서 조정 가능
- 의도적 실패 시뮬레이션은 `application.yaml`의 `notification.mock.email.failure-rate` (0.0~1.0)로 제어 — 테스트에서는 0 또는 1로 고정
- "비즈니스 트랜잭션과 알림의 결합 차단"은 컨트롤러가 outbox INSERT만 책임지고 발송 실패가 INSERT 트랜잭션을 롤백시키지 못하는 구조로 충족 (실패는 워커 트랜잭션에서만 발생)

---

## 미구현 / 추후 과제 (README에 기록)

- 분산 락(Redis 등) — DB CAS로 충분, 도입 시 `LockProvider` 인터페이스만 추가
- Kafka/SQS Producer — Outbox 그대로 두고 별도 CDC/Producer 워커로 교체 가능
- 모니터링/알림 — DEAD_LETTER 수가 임계치 초과 시 메트릭 노출 정도가 적절. 본 과제 범위 외.
