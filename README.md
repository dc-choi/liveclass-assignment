# 라이브클래스 채용 과제 BE-C — 알림 발송 시스템

> 이벤트 기반 / 비동기 / 운영 고려형 알림 시스템.
> Outbox 테이블 + 폴링 워커 패턴으로 메시지 브로커 없이도 트랜잭션 정합성, 재시도, 다중 인스턴스 분배, 크래시 복구를 모두 제공.

**Repository**: https://github.com/dc-choi/liveclass-assignment

---

## 프로젝트 개요

학습 관리 시스템에서 발생하는 다양한 이벤트(수강 신청 완료, 결제 확정, 강의 시작 D-1, 취소 처리 등)를 사용자에게 이메일/인앱 알림으로 발송하는 시스템. 핵심 요건은 단순 발송이 아니라 **운영 안전성**:

- **비즈니스 트랜잭션과의 결합 차단**: 알림 실패가 결제/수강신청 트랜잭션을 롤백시키지 않아야 함. 단순 try-catch swallow가 아닌 **outbox 패턴**으로 구조적 분리.
- **중복 발송 방지**: 동시에 같은 이벤트가 여러 번 들어와도 알림은 정확히 1회 등록.
- **재시도 가능성**: 일시 장애에 대한 지수 백오프 재시도, 영구 실패는 즉시 DEAD_LETTER로 분리.
- **운영 시나리오 대응**: 서버 재시작 후 미처리 알림 유실 없음, 다중 인스턴스 환경에서 중복 처리 없음, 처리 중 멈춘 알림 자동 회수, **finalizer CAS로 lost-lock 시나리오까지 안전 처리**.
- **운영 환경 전환 가능**: 메시지 브로커 없이 구현하되, Kafka/SQS로 옮길 수 있는 구조.
- **감사 추적**: 누가 알림을 등록(`requested_by`)했는지, DEAD_LETTER를 부활(`restored_by/at/count`)시켰는지 컬럼 단위로 보관.

## 기술 스택

| 레이어 | 선택 | 사유 |
|---|---|---|
| 언어 / 빌드 | Java 21 + Gradle 9 | 과제 명세 (Spring Boot) |
| 프레임워크 | Spring Boot 4.0.6 | 최신 LTS-pre, Jakarta EE 11, Jackson 3 |
| ORM | Spring Data JPA + Hibernate 6 | 표준, CAS UPDATE / @Modifying 으로 락 패턴 표현 |
| DB | H2 (인메모리, MODE=MySQL) | 과제 범위 — 운영 DB(MySQL/PostgreSQL) 호환되도록 SQL 작성 |
| 비동기 | `@Scheduled` 폴링 + `ThreadPoolTaskExecutor` | 메시지 브로커 없이 운영 가능. Kafka 전환 시 폴링 워커만 Consumer/Debezium으로 교체 |
| Auditing | Spring Data JPA Auditing + Clock 빈 | createdAt/updatedAt 자동. `requested_by` / `restored_by`/`at`/`count` audit 컬럼. 운영 시 컨테이너 TZ=UTC 권장 (decisions.md 참조) |
| 검증 | Bean Validation (jakarta.validation) | DTO 단위 검증 |
| 테스트 | JUnit 5 + Awaitility + Mockito (@MockitoBean) | 통합/단위/동시성/비동기 |

## 실행 방법

### 로컬 실행

```bash
# 운영 모드 (H2 콘솔 비활성)
./gradlew bootRun

# 개발 모드 (H2 콘솔 + DEBUG 로깅)
./gradlew bootRun --args='--spring.profiles.active=dev'
```

기본 포트 8080. dev profile에서 H2 콘솔: http://localhost:8080/h2-console (JDBC URL: `jdbc:h2:mem:liveclass`, user `sa`, no password).

빠른 동작 확인:

```bash
# 1) 알림 등록 (PUT, 멱등 키는 클라이언트가 결정)
curl -i -X PUT http://localhost:8080/api/v1/notifications/enrollment-completed:42:e-1 \
  -H 'X-User-Id: 1' -H 'Content-Type: application/json' \
  -d '{"recipientId": 42, "type": "ENROLLMENT_COMPLETED", "channel": "EMAIL"}'

# 2) 같은 키 재호출 — 200 OK + 첫 호출자(requestedBy=1) 보존
curl -i -X PUT http://localhost:8080/api/v1/notifications/enrollment-completed:42:e-1 \
  -H 'X-User-Id: 999' -H 'Content-Type: application/json' \
  -d '{"recipientId": 999, "type": "PAYMENT_CONFIRMED", "channel": "IN_APP"}'

# 3) 본인 알림 목록
curl -s 'http://localhost:8080/api/v1/notifications?page=0&size=10' \
  -H 'X-User-Id: 42' | jq

# 4) DEAD_LETTER 알림 수동 부활 (어드민)
curl -i -X POST http://localhost:8080/api/v1/admin/notifications/3/retry \
  -H 'X-Admin-Id: 9001'
```

자세한 API 예시는 [docs/api.md](docs/api.md).

### 도커 실행

```bash
./gradlew bootJar
docker run --rm -p 8080:8080 \
  -v "$PWD/build/libs:/app" \
  eclipse-temurin:21-jre \
  java -jar /app/liveclass-assignment-0.0.1-SNAPSHOT.jar
```

### 테스트 실행

```bash
./gradlew test                                # 전체 (89/0)
./gradlew test --tests '*Concurrency*'        # 동시성만
./gradlew test --tests '*EndToEnd*'           # 종합 시나리오
./gradlew test --tests '*FinalizerCas*'       # CAS finalize 검증
./gradlew test --tests '*RealRetryPolicy*'    # 실 정책 통합
```

## 요구사항 해석 및 가정

요구사항 해석과 개선 의견은 [docs/decisions.md](docs/decisions.md)에 별도로 정리. 주요 가정:

1. **인증/식별자 (X-User-Id, X-Admin-Id)**: 헤더로 호출자 ID를 전달하는 방식으로 간략화 (과제 허용 범위). 호출자 ≠ 수신자일 수 있다 (어드민이 사용자에게 알림 등록). 등록 API는 본문에 `recipientId`를, 어드민 API는 별도 헤더 `X-Admin-Id`로 audit 트래킹.
2. **멱등 키**: 클라이언트가 직접 결정해 PUT path로 전달. 권장 형식 `{type}:{recipientId}:{eventId}`. 서버 자동 생성 안 함.
3. **DB**: H2 인메모리 (MODE=MySQL). CAS UPDATE 패턴이 모든 RDBMS 호환되도록 작성.
4. **외부 시스템**: SMTP/SES 호출은 Mock(로그). 의도적 실패 비율은 `notification.mock.email.failure-rate`로 시뮬레이션.
5. **시간 의존성**: 모든 시각 결정은 Clock 빈 경계로 모음 — 테스트에서 시간 이동 가능.
6. **at-least-once 보장**: 중복 처리 차단(다중 인스턴스 락)과 별개로, 외부 발송이 lockTtl을 초과하는 race 시나리오는 한 번 더 발송될 수 있음 — `Sender`가 멱등이거나(이메일 message-id 중복 차단 등) 클라이언트가 멱등 처리해야 함.

## 설계 결정과 이유

### 1) 비동기 처리: Outbox + 폴링 워커

| 옵션 | 채택 | 사유 |
|---|---|---|
| **Outbox(DB) + @Scheduled 폴링** | ✅ | 트랜잭션 정합성 + 재시작 유실 없음 + 다중 인스턴스 분배. Kafka 전환 시 Producer로 교체 또는 Debezium CDC로 outbox tail. |
| Spring `ApplicationEvent` + `@Async` | ❌ | 인메모리 → 재시작 유실. 결국 outbox 필요. |
| `BlockingQueue` 직접 구현 | ❌ | 위와 동일. |

API는 `Notification` row를 `PENDING`으로 INSERT만 하고 즉시 응답. 발송 실패가 INSERT 트랜잭션을 롤백시키지 못하는 구조.

### 2) 다중 인스턴스 락 + Finalizer CAS (**M12 강화**)

```sql
-- 락 획득
UPDATE notification SET status='PROCESSING', locked_by=?, locked_until=?
WHERE id=? AND status='PENDING' AND next_attempt_at<=NOW()
  AND (locked_until IS NULL OR locked_until < NOW())

-- finalizer CAS — lockedBy 일치 시에만 commit
UPDATE notification SET status='SENT', sent_at=?, locked_by=NULL, ...
WHERE id=? AND status='PROCESSING' AND locked_by=?
```

영향 행 0이면 reaper가 회수했거나 다른 워커가 가져갔다는 신호 → `DispatchResult.LOST_LOCK`. **외부 발송이 lockTtl을 넘긴 race에서도 잘못된 워커가 SENT를 commit하는 결함을 막는다.**

### 3) 멱등성

DB UNIQUE(`dedup_key`) 제약 + 사전 read + saveAndFlush + catch 후 재read. 30 스레드 동시 등록 → 1건만 INSERT 검증.

### 4) 재시도 정책

- max_attempts: 5, 백오프 1m → 5m → 15m → 1h → 6h
- **영구 실패 분리** (M12): `PermanentSenderFailureException` 던지면 attemptCount 1만 증가 후 즉시 DEAD_LETTER. 5번 재시도 비용 절약.
- DEAD_LETTER는 `POST /admin/.../retry`로 부활 (X-Admin-Id 필수, restore_count++ 추적).

### 5) 도메인 예외 분리 (**M12**)

`NotificationStateException`(409 Conflict) vs 일반 `IllegalStateException`(500). 도메인 위반은 클라이언트 책임이고, 라이브러리 내부 IllegalState는 서버 버그 — 둘이 한 응답 코드로 둔갑되지 않게 분리.

### 6) Audit (**M11**)

- `requested_by`: 등록 호출자 ID (X-User-Id) — "최초 호출자 = 책임자"
- `restored_by`/`restored_at`/`restore_count`: 어드민 부활 추적

### 7) 운영 환경 전환 경로

- **Kafka 도입**: outbox 그대로, 폴링 워커 → Debezium CDC + Kafka Producer/Consumer
- **외부 SMTP/SES**: `EmailSender` 구현체만 교체. `NotificationSender.timeout()` 가이드로 lockTtl과의 관계 강제.
- **분산 락 (Redis)**: 현 DB CAS로 충분. 도입 시 `LockProvider` 인터페이스만 추가.

## API 목록 및 예시

| Method | Path | 헤더 | 설명 |
|---|---|---|---|
| PUT | `/api/v1/notifications/{dedupKey}` | X-User-Id | 등록 (멱등). 응답에 `requestedBy` 포함. |
| GET | `/api/v1/notifications/{id}` | X-User-Id | 본인 알림 단건 조회 |
| GET | `/api/v1/notifications` | X-User-Id | 목록 (페이징, read 필터) |
| PATCH | `/api/v1/notifications/{id}/read` | X-User-Id | 읽음 (멱등) |
| POST | `/api/v1/admin/notifications/{id}/retry` | **X-Admin-Id** | DEAD_LETTER 부활. 응답에 `restoredBy`, `restoreCount` 포함 |

샘플 요청/응답: [docs/api.md](docs/api.md).

## 데이터 모델 설명

| 테이블 | 설명 |
|---|---|
| `notification` | 알림 outbox. 상태/시도/락/audit/restore 컬럼 모두 단일 row |

ERD: [docs/erd.md](docs/erd.md).

## 테스트 실행 방법

```bash
./gradlew test
```

총 **90개 테스트** — 전부 통과 상태로 제출:

| 카테고리 | 개수 | 핵심 검증 |
|---|---|---|
| 도메인 단위 | 19 | 상태 전이, audit, assertOwnedBy, markSent null 검증 |
| Repository | 2 | UNIQUE 제약, dedup_key 조회 |
| 등록 동시성 | 2 | 30 스레드 같은 키 → 1건만 INSERT |
| Sender 단위 | 6 | failureRate 0/1, 채널 라우팅 |
| RetryPolicy | 3 | 지수 백오프 + 클램프 |
| Dispatcher | 7 | 락 충돌 SKIPPED, 재시도/DEAD_LETTER, **PermanentFailure 즉시 DEAD_LETTER** |
| Dispatcher (실 정책) | 2 | 실 ExponentialBackoffRetryPolicy 통합 |
| **Finalizer CAS** | 6 | **LOST_LOCK 시나리오** — reaper 회수 후 SENT 마킹 거부 |
| WorkerIdentity | 4 | host:pid#uuid 형식 (이전 결함 회귀 가드) |
| 폴링 워커 | 3 | 자동 SENT 전이, scheduled_at 게이트 |
| Reaper | 3 | 만료 락 회수 |
| Web 컨트롤러 | 17 | 등록/조회/페이징/필터/검증/헤더 변환 실패, **페이징 sort 안정성**, **dedupKey 256자 초과 차단** |
| 선택 엔드포인트 | 6 | 읽음, **admin retry audit** (멱등 PENDING + SENT 거부) |
| **markAsRead 동시성** | 2 | **100 스레드 동시 read → OptimisticLock 0회**, 다른 사용자 거부 |
| **manualRetry 동시성** | 3 | **5 스레드 동시 retry → restoreCount 정확히 1**, PENDING 멱등, SENT 거부 |
| **종합 시나리오** | 4 | 자동 처리, 워커 사망 복구, 동시 등록 1번만 발송, **DEAD_LETTER 부활 → SENT** |
| ApplicationContext 로드 | 1 | Spring 컨텍스트 정상 시작 (자동 생성 스캐폴드) |

## 미구현 / 제약사항

- **알림 템플릿 관리** (선택): `payload`/`renderedSubject`/`renderedBody` 컬럼만 보존. 템플릿 도입 시 별도 테이블 + Renderer 추가.
- **분산 락 (Redis)**: DB CAS로 충분. 도입 시 `LockProvider` 인터페이스만 추가.
- **메트릭/모니터링**: DEAD_LETTER 카운트, LOST_LOCK 빈도, 발송 지연, 워커 큐 깊이 등 — Spring Boot Actuator + Micrometer로 추가 가능. 본 과제 범위 외.
- **어드민 인증/RBAC**: `X-Admin-Id` 헤더 수신만 강제. 권한 검증은 별도 게이트웨이/네트워크 격리/M2M 토큰 도입 필요.
- **이메일 실제 발송**: Mock(로그). `EmailSender` 구현체 교체로 SMTP/SES 도입.
- **DB**: H2 인메모리만. 운영은 MySQL/PostgreSQL — 본 코드의 SQL은 표준 호환.
- **NotificationType**: enum 4종 한정 (명세 기준). 운영에서 동적 타입 추가가 필요하면 string + 별도 등록 테이블로 전환.
- **markAsRead audit 미보강**: 누가 언제 read 처리했는지 기록 안 함 (`readAt` 만). 다중 기기 시나리오에서 마지막 기기 정보가 필요하면 별도 audit 컬럼 추가.
- **다중 인스턴스 진짜 통합 테스트**: JVM 단일 컨텍스트에서 워커 풀로 시뮬레이션. 실제 컨테이너 2대 이상 띄운 검증은 본 과제 범위 외.
- **NotificationCommandService 단일 클래스**: register / markAsRead / manualRetry 세 책임을 한 클래스에 둠. 본 과제 규모에서는 단일 클래스가 더 명확. 운영 코드 규모가 커지면 RegisterService / ReadService / AdminRetryService 로 분리 권장.
- **운영 DB 마이그레이션**: `ddl-auto: create-drop` 은 H2 인메모리 전용. 운영 도입 시 `validate` + Flyway/Liquibase 도구 도입 필요 (decisions.md 참조).
- **운영 인덱스 / 보안 헤더**: 데이터 규모 / 보안 강화 시 `(recipient_id, read_at, created_at)` 인덱스 추가, `server.server-header=` 비활성화 권장 (decisions.md 참조).
- **LICENSE / GitHub Actions CI**: 채용 과제 범위 외라 미설정. 운영 도입 시 LICENSE (Apache 2.0 등) 명시 + CI 파이프라인(빌드 + 테스트 + 린트) 추가 권장.

## AI 활용 범위

본 프로젝트는 **Claude Code(Anthropic)를 코드 작성 도구로 활용**해 진행. 명세상 "AI 사용 후 결과물을 얼마나 자기 것으로 만들었는지"가 평가 기준이라 사실관계를 명시.

### 본인이 결정하고 승인한 부분 (결과물 책임)

코드 라인을 직접 타이핑하지 않더라도 **무엇을 / 왜 / 언제 만들지의 의사결정과 승인이 본인 행위**이며, 이것이 결과물의 책임 소재. 본 프로젝트의 모든 설계와 코드는 본인 검토·승인을 거쳤다.

- **과제 선택**:
  - 5개 과제 중 BE-C(알림 발송 시스템) 선택
- **모든 설계 결정 검토·승인**:
  - outbox + 폴링 워커 채택
  - DB CAS UPDATE 락 + Finalizer CAS
  - 도메인 예외 분리 (`NotificationStateException`)
  - 영구 실패 분리 (`PermanentSenderFailureException`)
  - audit 컬럼 분리 (`requested_by` / `restored_*`)
  - 매 마일스톤 플랜을 사전 검토 후 승인
  - 면접 시 결정 근거와 트레이드오프 직접 설명 가능
- **핵심 설계 결정 가이드**:
  - PUT vs POST 멱등 토론에서 **PUT 시맨틱 선호** 결정 (REST 시맨틱이 더 또렷)
  - 인증 방식 `X-User-Id` 헤더 채택 결정
- **워크플로우 정착**:
  - "각 플랜이 끝나면 무조건 커밋" 지시
  - 마일스톤=커밋 + 0 failures 게이트 패턴
- **결함 직접 지적**:
  - PUT 등록 컨트롤러의 dead parameter(`callerId` 미사용) 결함 발견
  - *"누가 이 알림 전송을 했는지 책임 추적이 어렵지 않나? 기존 로직들이 올바른지 잘 모르겠음."*
  - 운영 감사 시각의 코드 리뷰 본능에서 나온 지적
  - 확장 흐름: `requested_by` audit 컬럼 도입 → 전수 코드 리뷰 → `restored_*` audit + admin 인증 강화
- **단계별 검토와 정정 요구**:
  - 매 마일스톤 결과물 검토 후 진행 여부 결정
  - AI 가 잘못 작성한 부분(예: 본 섹션 초안의 자기 칭찬성 표현)은 즉시 정정 요구
  - "설계는 내가 승인한 거니깐 내가 한 거지" — 검토·승인이 본인 행위라는 시각 명확화

### Claude Code 를 도구로 활용한 부분

- **설계 안 초안 작성과 트레이드오프 정리**:
  - 본인 검토 후 채택 또는 정정 (예: PUT/X-User-Id 결정 토론)
- **코드 작성**:
  - 도메인 / Repository / Service / Controller / 테스트 / 설정
- **빌드 진단과 라이브러리 호환성 점검**:
  - Spring Boot 4.0 starter 검증 (context7)
  - `@MockitoBean` SenderRegistry race 회피 (lazy 빌드)
  - Lombok `@Qualifier` 어노테이션 복사 (`lombok.config`)
  - `ManagementFactory.getName()` pid 중복 결함 발견
- **전수 코드 리뷰 분석**:
  - 본인 요청 후 46개 항목 발견 + 영향도 분류
- **문서 작성**:
  - 본인 검토·정정 후 확정

### 결과물에 대한 책임

- 모든 설계 결정과 변경 사항이 본인 검토·승인을 거침 → **결과물은 본인의 것**
- AI 는 코드 작성 도구이며, 무엇을 / 왜 / 언제 만들지의 의사결정은 본인 책임
- 면접 시 모든 설계 결정의 근거, 코드 위치, 트레이드오프를 직접 설명 가능

---

## 추가 문서

- [docs/architecture.md](docs/architecture.md) — 비동기 처리 시퀀스, 재시도/CAS 정책, 트랜잭션 경계, **알려진 race 시나리오**
- [docs/api.md](docs/api.md) — 모든 엔드포인트 샘플 요청/응답
- [docs/erd.md](docs/erd.md) — 스키마 + 인덱스 + audit 컬럼 의도
- [docs/decisions.md](docs/decisions.md) — 요구사항 해석 + 개선 의견 + 평가자 가이드 + race 시나리오 대응
- [docs/assignment.md](docs/assignment.md) — 채용 과제 원본 명세 (참조용)

마일스톤 흐름과 결함 발견 → 수정 추적은 `git log` 와 [docs/decisions.md](docs/decisions.md) 의 "평가자에게" 섹션에서 확인 가능.
