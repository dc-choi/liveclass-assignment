# 라이브클래스 채용 과제 BE-C — 알림 발송 시스템

> 이벤트 기반 / 비동기 / 운영 고려형 알림 시스템.
> Outbox 테이블 + 폴링 워커 패턴으로 메시지 브로커 없이도 트랜잭션 정합성, 재시도, 다중 인스턴스 분배, 크래시 복구를 모두 제공.

---

## 프로젝트 개요

학습 관리 시스템에서 발생하는 다양한 이벤트(수강 신청 완료, 결제 확정, 강의 시작 D-1, 취소 처리 등)를 사용자에게 이메일/인앱 알림으로 발송하는 시스템. 핵심 요건은 단순 발송이 아니라 운영 안전성:

- **비즈니스 트랜잭션과의 결합 차단**: 알림 실패가 결제/수강신청 트랜잭션을 롤백시키지 않아야 함. 단순 try-catch swallow가 아닌 **outbox 패턴**으로 구조적 분리.
- **중복 발송 방지**: 동시에 같은 이벤트가 여러 번 들어와도 알림은 정확히 1회.
- **재시도 가능성**: 일시 장애에 대한 지수 백오프 재시도, 영구 실패는 DEAD_LETTER로 보관.
- **운영 시나리오 대응**: 서버 재시작 후 미처리 알림 유실 없음, 다중 인스턴스 환경에서 중복 처리 없음, 처리 중 멈춘 알림 자동 회수.
- **운영 환경 전환 가능**: 메시지 브로커 없이 구현하되, Kafka/SQS로 옮길 수 있는 구조.

## 기술 스택

| 레이어 | 선택 | 사유 |
|---|---|---|
| 언어 / 빌드 | Java 21 + Gradle 9 | 과제 명세 (Spring Boot) |
| 프레임워크 | Spring Boot 4.0.6 | 최신 LTS-pre, Jakarta EE 11, Jackson 3 |
| ORM | Spring Data JPA + Hibernate | 표준, CAS UPDATE / @Modifying 으로 락 패턴 표현 |
| DB | H2 (인메모리, MODE=MySQL) | 과제 범위 — 운영 DB(MySQL/PostgreSQL) 호환되도록 SQL 작성 |
| 비동기 | `@Scheduled` 폴링 + `ThreadPoolTaskExecutor` | 메시지 브로커 없이 운영 가능. 실제 운영 환경으로 전환 시 폴링 워커만 Kafka Consumer/Debezium으로 교체. |
| 검증 | Bean Validation (jakarta.validation) | DTO 단위 검증 |
| 테스트 | JUnit 5 + Awaitility + Mockito | 통합/단위/동시성/비동기 |

## 실행 방법

### 로컬 실행

```bash
./gradlew bootRun
```

기본 포트 8080. H2 콘솔: http://localhost:8080/h2-console (JDBC URL: `jdbc:h2:mem:liveclass`, user `sa`, no password).

빠른 동작 확인:

```bash
# 1) 알림 등록 (PUT, 멱등 키는 클라이언트가 결정)
curl -i -X PUT http://localhost:8080/api/v1/notifications/enrollment-completed:42:e-1 \
  -H 'X-User-Id: 1' -H 'Content-Type: application/json' \
  -d '{"recipientId": 42, "type": "ENROLLMENT_COMPLETED", "channel": "EMAIL"}'

# 2) 같은 키 재호출 — 200 OK (기존 리소스, 본문 무시)
curl -i -X PUT http://localhost:8080/api/v1/notifications/enrollment-completed:42:e-1 \
  -H 'X-User-Id: 1' -H 'Content-Type: application/json' \
  -d '{"recipientId": 999, "type": "PAYMENT_CONFIRMED", "channel": "IN_APP"}'

# 3) 본인 알림 목록
curl -s 'http://localhost:8080/api/v1/notifications?page=0&size=10' \
  -H 'X-User-Id: 42' | jq

# 4) 단일 조회 (id 는 PUT 응답의 id 사용)
curl -s http://localhost:8080/api/v1/notifications/1 -H 'X-User-Id: 42' | jq
```

자세한 API 예시는 [docs/api.md](docs/api.md).

### 도커 실행

도커파일은 본 과제 범위 외이나, 표준 Spring Boot 이미지로 빌드 가능:

```bash
./gradlew bootJar
docker run --rm -p 8080:8080 \
  -v "$PWD/build/libs:/app" \
  eclipse-temurin:21-jre \
  java -jar /app/liveclass-assignment-0.0.1-SNAPSHOT.jar
```

### 테스트 실행

```bash
./gradlew test                    # 전체
./gradlew test --tests '*Concurrency*'   # 동시성만
./gradlew test --tests '*EndToEnd*'      # 종합 시나리오
```

테스트 결과 리포트: `build/reports/tests/test/index.html`.

## 요구사항 해석 및 가정

요구사항 해석과 개선 의견은 [docs/decisions.md](docs/decisions.md)에 별도로 정리. 주요 가정:

1. **인증/식별자**: `X-User-Id` 헤더로 호출자 ID 전달 (과제 허용 범위, 간략 처리). **호출자 ID는 알림 수신자 ID와 다를 수 있다** (예: 시스템 어드민이 사용자에게 알림 발송). 등록 API는 본문에 `recipientId`를 명시적으로 받음. 추후 JWT 도입 시 `Authorization: Bearer ...` + `@AuthenticationPrincipal`로 자연스럽게 교체 가능.
2. **멱등 키**: 클라이언트가 직접 결정해 PUT path로 전달 (`PUT /api/v1/notifications/{dedupKey}`). 권장 형식 `{type}:{recipientId}:{eventId}`. 서버가 자동 생성하지 않음 — 키 정의 책임을 명확히 한다.
3. **DB**: H2 인메모리 (MODE=MySQL). 운영 DB(MySQL/PostgreSQL) 호환되도록 SQL은 `FOR UPDATE SKIP LOCKED` 미사용, 대신 조건부 UPDATE(CAS) 패턴 채택. 이는 H2에서도 동일하게 작동한다.
4. **외부 시스템**: 실제 SMTP/SES 호출은 Mock(로그 출력)으로 대체. `notification.mock.email.failure-rate`로 의도적 실패 비율 시뮬레이션 가능.
5. **시간 기반 동작**: `Clock` 빈을 주입해 모든 시각 결정을 외부화 — 테스트에서 시간 이동 가능, 운영에서는 시스템 시계.

## 설계 결정과 이유

### 1) 비동기 처리: Outbox + 폴링 워커

| 옵션 | 채택 여부 | 사유 |
|---|---|---|
| **Outbox(DB) + @Scheduled 폴링 워커** | ✅ | 비즈니스 트랜잭션과 같은 DB에 INSERT만 — 트랜잭션 정합성. 인메모리 큐가 없어 서버 재시작 유실 없음. 다중 인스턴스에서 DB 락으로 분배. Kafka 전환 시 Producer로 교체 또는 Debezium CDC 도입 가능. |
| Spring `ApplicationEvent` + `@Async` | ❌ | 인메모리 → 재시작 유실. 다중 인스턴스 분배 불가. 결국 outbox 필요. |
| `BlockingQueue` 직접 구현 | ❌ | 위와 동일. |

API 컨트롤러는 `Notification` row를 `PENDING`으로 INSERT만 하고 즉시 응답. 발송은 별도 폴링 워커가 처리. 실패가 INSERT 트랜잭션을 롤백시키지 않아 비즈니스 트랜잭션과의 결합이 차단된다.

### 2) 다중 인스턴스 락: DB CAS UPDATE

```sql
UPDATE notification
SET status='PROCESSING', locked_by=?, locked_until=?
WHERE id=? AND status='PENDING' AND next_attempt_at<=NOW()
  AND (locked_until IS NULL OR locked_until < NOW())
```

영향 행 수가 1이면 락 획득, 0이면 다른 워커가 가져감(skip). Spring Data JPA `@Modifying` 쿼리로 한 줄 표현. `@Version`도 함께 둬서 OPTIMISTIC 락 가능.

`FOR UPDATE SKIP LOCKED` 미사용 이유: H2 호환 + 행 단위 명시적 CAS가 의도가 더 또렷해 운영 시 진단/디버깅 용이.

### 3) 멱등성: DB UNIQUE 제약 + 응용 분기

- `dedup_key VARCHAR UNIQUE NOT NULL`
- 등록 시 사전 read → 없으면 INSERT 시도 → `DataIntegrityViolationException`이 잡히면 다시 read해서 회수.
- 동시 N개 요청 → 1건만 INSERT, N-1은 기존 ID 회수. 30 스레드 동시성 테스트로 검증.

### 4) 재시도 정책: 지수 백오프 + DEAD_LETTER

- max_attempts: 5 (`application.yaml`)
- 백오프: 1m → 5m → 15m → 1h → 6h. 인덱스 초과 시 마지막 값 클램프.
- 실패마다 `last_error` 기록.
- attempt_count == max_attempts 시 DEAD_LETTER 전이. 수동 재시도(`POST /admin/.../retry`) 가능.

### 5) Stuck Reaper: at-least-once 복구

`PROCESSING` 상태로 `lockedUntil`이 만료된 알림은 워커가 죽었거나 lockTtl 안에 끝나지 못한 경우. Reaper가 주기적으로 `PENDING`으로 회수 → 다음 폴링이 픽업.

`attemptCount`는 증가시키지 않는다. 스턱은 발송 실패가 아닐 수 있고(워커 사망/네트워크), 정확한 구분이 불가능하므로 보수적으로 한 번 더 발송될 가능성을 감수한다 — **at-least-once** 보장.

### 6) 트랜잭션 경계: 락 획득 / Sender 호출 / 결과 반영 분리

외부 I/O(SMTP, SES, FCM 등)가 트랜잭션을 길게 잡지 않게 하기 위해:

1. `NotificationLocker.tryAcquire` — 짧은 트랜잭션, CAS UPDATE 1줄
2. `Sender.send()` — 트랜잭션 외부, 외부 호출
3. `NotificationFinalizer.finalizeSuccess/Failure` — 짧은 트랜잭션, 상태 전이 + DB 저장

3단계 분리는 self-invocation으로 `@Transactional`이 무력화되는 문제도 동시에 회피한다.

### 7) 운영 환경 전환 경로

- **Kafka 도입**: `NotificationCommandService`(등록)는 그대로. 폴링 워커 → Debezium CDC + Kafka Producer로 교체, Consumer가 `Dispatcher`를 호출. Sender 인터페이스 그대로 재사용.
- **외부 SMTP/SES**: `EmailSender` 구현체만 교체 — 인터페이스 동일.
- **Redis 분산 락**: 현 DB CAS로 충분. 도입 시 `LockProvider` 인터페이스만 추가하면 됨 — 현 단계에선 over-engineering으로 판단해 도입 안 함.

자세한 다이어그램과 시퀀스: [docs/architecture.md](docs/architecture.md).

## API 목록 및 예시

| Method | Path | 설명 |
|---|---|---|
| PUT | `/api/v1/notifications/{dedupKey}` | 발송 요청 등록 (멱등) |
| GET | `/api/v1/notifications/{id}` | 단일 알림 상태 조회 |
| GET | `/api/v1/notifications` | 본인 알림 목록 (페이징, read 필터) |
| PATCH | `/api/v1/notifications/{id}/read` | 읽음 처리 (멱등) |
| POST | `/api/v1/admin/notifications/{id}/retry` | DEAD_LETTER 수동 재시도 |

샘플 요청/응답 전체: [docs/api.md](docs/api.md).

## 데이터 모델 설명

| 테이블 | 설명 |
|---|---|
| `notification` | 알림 outbox. 상태/시도 횟수/락/audit 모두 단일 row에 보관 |

ERD 및 컬럼별 의미: [docs/erd.md](docs/erd.md).

## 테스트 실행 방법

```bash
./gradlew test
```

총 64개 테스트 — 전부 통과 상태로 제출:

| 카테고리 | 개수 | 핵심 검증 |
|---|---|---|
| 도메인 단위 | 18 | 상태 전이 (정상/실패/DEAD_LETTER), 잘못된 전이 거부, 멱등 read |
| Repository | 2 | UNIQUE 제약, dedupKey 조회 |
| 등록 동시성 | 2 | 30 스레드 같은 키 → 1건만 INSERT |
| Sender 단위 | 6 | failureRate 0/1, 채널 라우팅, 누락/중복 거부 |
| RetryPolicy | 3 | 지수 백오프, 클램프, 검증 |
| Dispatcher | 6 | 첫 성공, N번 실패 후 성공, DEAD_LETTER, 락 충돌, 동시 워커 1번만 SENT |
| 폴링 워커 | 3 | 자동 SENT 전이, 다중 알림, 시각 미도래는 미픽업 |
| Reaper | 3 | 만료 락 회수, 활성 락 보존, 비-PROCESSING 무영향 |
| Web 컨트롤러 | 13 | 등록/조회/페이징/필터/검증 실패 |
| 선택 엔드포인트 | 4 | 읽음 멱등, 수동 재시도, 잘못된 상태 거부 |
| **종합 시나리오** | 3 | 자동 처리, 워커 사망 → reaper 복구 → 재발송, 동시 등록 → 1번만 발송 |

## 미구현 / 제약사항

- **알림 템플릿 관리** (선택 구현): `payload`(JSON)와 `rendered_subject/body` 컬럼만 둠. 템플릿 엔진 도입 시 별도 테이블 + Renderer만 추가하면 됨. 시간 분배상 우선순위 낮춰 미구현.
- **분산 락 (Redis 등)**: DB CAS만으로 다중 인스턴스 분배가 충분하므로 도입하지 않음. 도입 시 `LockProvider` 인터페이스만 추가.
- **메트릭/모니터링**: DEAD_LETTER 수, 발송 지연, 워커 큐 깊이 등 — 운영 시 필요하나 본 과제 범위 외. Spring Boot Actuator + Micrometer로 손쉽게 추가 가능.
- **어드민 인증/RBAC**: `/admin` 엔드포인트는 별도 인증 없이 노출. 운영에서는 별도 게이트웨이/네트워크 격리 필요.
- **이메일 실제 발송**: Mock(로그). 실 SMTP/SES 도입 시 `EmailSender` 구현체 교체.
- **DB**: H2 인메모리만. 운영 환경에서는 MySQL/PostgreSQL로 전환. 본 코드의 SQL은 표준 호환.

## AI 활용 범위

- **설계 단계**: ChatGPT/Claude로 outbox 패턴 vs `@Async` 트레이드오프, CAS UPDATE 패턴, Spring `@MockitoBean` 사용법 등 일반 지식을 빠르게 정리. 산출 결과를 그대로 복사하지 않고 본 과제 컨텍스트(H2/Spring Boot 4.0/JPA)에 맞춰 직접 코드를 작성·검증.
- **코드 생성**: 도메인 상태 전이 메서드, RetryPolicy 백오프 계산, 통합 테스트 시나리오 등 보일러플레이트 부분은 LLM이 초안을 작성한 뒤 본인 검토로 시그니처/예외/네이밍 다듬음. 모든 코드는 `./gradlew test`로 실제 실행 검증.
- **검증된 핵심 결정**: Outbox 패턴 채택 사유, CAS UPDATE 선택 근거, Stuck Reaper의 attemptCount 비증가 정책, PUT 기반 멱등 등록 (vs `POST + Idempotency-Key`) — 모두 본인이 트레이드오프를 평가하고 결정. 채용 면접 시 모든 결정 사항을 직접 설명할 수 있음.
- **AI에 의존하지 않은 부분**: 트랜잭션 경계 분리(락/외부 호출/결과 반영), `@MockitoBean`이 컨텍스트 시작 시점에 channel() stub을 적용하지 못하는 문제와 SenderRegistry lazy 빌드로의 회피, Lombok `@Qualifier` 어노테이션 복사를 위한 `lombok.config` 등은 빌드 실패를 보고 직접 진단·해결.

---

## 추가 문서

- [docs/plan.md](docs/plan.md) — 구현 시작 시점에 사용자 승인을 받은 전체 설계/마일스톤 플랜
- [docs/architecture.md](docs/architecture.md) — 비동기 처리 구조 시퀀스, 재시도 정책 상세, 트랜잭션 경계
- [docs/api.md](docs/api.md) — 모든 엔드포인트 샘플 요청/응답 (curl)
- [docs/erd.md](docs/erd.md) — 스키마 + 인덱스 + 컬럼별 의도
- [docs/decisions.md](docs/decisions.md) — 요구사항 해석 및 개선 의견
- [docs/assignment.md](docs/assignment.md) — 채용 과제 원본 명세 (참조용)
