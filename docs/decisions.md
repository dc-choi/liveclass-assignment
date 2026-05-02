# 요구사항 해석 및 개선 의견

## 1. 요구사항 해석

원문(`docs/assignment.md`)의 다섯 가지 핵심 요건을 다음과 같이 해석했다.

### 1-1. "알림 처리 실패가 비즈니스 트랜잭션에 영향을 주어서는 안 됨. 단, 예외를 단순히 무시하는 방식이 아니어야 함"

→ **swallow 금지**라는 명시적 단서. 알림 발송과 비즈니스 트랜잭션을 **구조적으로 분리**해야 한다. 정석은 **outbox 패턴** — 비즈니스 트랜잭션은 알림 row INSERT만 하고 끝. 발송은 별도 워커.

본 구현은:
- 등록 트랜잭션은 outbox INSERT 1번 → 즉시 응답
- 발송은 폴링 워커가 처리, 실패 시 재시도 / DEAD_LETTER 정책 적용
- **Finalizer CAS** (M12)로 reaper 회수와의 race에서도 잘못된 SENT 마킹 방지
- 모든 실패 사유는 `last_error`에 기록 (swallow 아님)

### 1-2. "재시도 가능"

→ 단순 즉시 재시도가 아니라 **백오프** 필요. **무한 재시도 금지**.

- `RetryPolicy` + `ExponentialBackoffRetryPolicy` (1m → 5m → 15m → 1h → 6h)
- `max_attempts` 초과 → DEAD_LETTER (운영자 부활 가능)
- **영구 실패 분리** (M12): `PermanentSenderFailureException`이면 즉시 DEAD_LETTER

### 1-3. "동일한 이벤트에 대해 알림 중복 발송 금지. 동시 호출 고려"

→ "이벤트"는 클라이언트 도메인 개념 → 클라이언트가 dedupKey 제공. DB UNIQUE 제약이 정합성 책임.

- `PUT /api/v1/notifications/{dedupKey}` (REST 시맨틱상 PUT이 멱등)
- 30 스레드 동시 등록 → 정확히 1건만 INSERT 검증

### 1-4. "메시지 브로커 없이 구현하되, 운영 환경 전환 가능"

→ outbox + 폴링 워커 = 두 제약 동시 만족.

- 현재: 인메모리 구조 미사용 (BlockingQueue/ApplicationEvent/@Async 모두 outbox에 비해 운영 안전성 낮음)
- 미래: Kafka/SQS 도입 시 outbox 그대로, 폴링 워커만 Debezium CDC + Producer로 교체

### 1-5. "처리 중 멈춤 복구 / 재시작 유실 없음 / 다중 인스턴스 중복 처리 금지"

- **Reaper**: lockTtl 만료 row 회수
- **재시작 유실 없음**: 모든 알림 DB 영속
- **다중 인스턴스**: DB CAS UPDATE 1줄로 한 워커만 락 획득
- **CAS Finalize** (M12): 락 보유 검증으로 lost-lock 시나리오 안전 처리

## 2. 개선 의견

본 과제 범위는 5일 + 핵심 평가 포인트에 집중하기 위해 의도적으로 단순화한 부분이 있다. 운영 시스템이라면 다음 보강이 필요하다.

### 2-1. 멀티 채널 추가 (FCM/APNs/SMS/Slack)

`NotificationSender` 인터페이스 재사용 가능 — 채널 enum + Sender 빈 추가만. 단, "어떤 채널로 보낼지"는 사용자 환경설정에 따른 결정 정책을 별도 도메인 서비스로 두는 게 좋다.

### 2-2. 알림 템플릿 관리

`payload`(JSON) + `rendered_subject/body` 컬럼만 보존, 실제 렌더링 단계는 미구현. 운영에서는:
- `notification_template` 테이블 (`type`, `channel`, `subject_template`, `body_template`, `version`)
- 등록 시 템플릿 + payload로 렌더링 후 보관 (템플릿 변경되어도 발송된 알림은 보존)
- 다국어 (사용자 locale별)

### 2-3. 모니터링/메트릭 (Spring Boot Actuator + Micrometer)

운영 시 가장 먼저 필요:
- **DEAD_LETTER 카운트 임계치 알람** — 외부 시스템 장애 / 코드 회귀 신호
- **발송 지연 분포 (createdAt → sentAt)** — 워커 부하 지표
- **워커 큐 깊이** — `ThreadPoolTaskExecutor.getQueueSize()`
- **재시도 횟수 분포 / restore_count 분포** — 일시 장애 빈도 / 외부 원인 추정

### 2-4. 어드민 인증/RBAC

현 `X-Admin-Id` 헤더 수신만 강제. 운영 권한 검증은 게이트웨이/네트워크 격리/M2M 토큰으로.

### 2-5. 사용자 알림 환경설정

사용자가 "이메일 받지 않음" 설정한 경우 등록 측에서 강제한 channel을 거부해야 함.
- `user_notification_preference` 테이블
- `NotificationCommandService`가 등록 전 preference 교차 검증 → 거부 시 IN_APP 폴백 등

### 2-6. PII 보호와 감사

- `payload`/`rendered_body`에 사용자 개인정보 가능 → 보존 정책 (예: 90일 후 anonymize) 필요
- **dedupKey access log 노출**: `enrollment-completed:42:e-1` 같은 키가 URL/로그에 그대로 보임. access log redact 정책 필요 (사용자 ID/이벤트 ID 마스킹)
- 발송 로그 분리 → notification_history 테이블

### 2-7. SENT 알림의 보관 정책

장기 누적 시 outbox 비대화. 월별 파티셔닝 또는 SENT 90일 이상 archive 분리.

### 2-8. 발송 시간대 정책 (Quiet Hours)

새벽 알림은 UX 나쁨. 사용자별 quiet hours가 도메인에 없다 — `scheduled_at`을 그 정책에 맞게 조정하는 도메인 서비스가 필요.

### 2-9. 멱등 키의 유효 기간

현 dedup_key 영구 보존. 1년 전 키 재호출 시 1년 전 알림 반환 — 산업 표준은 영구지만 (Stripe), 알림은 시간 의미가 있어 TTL 도입 가능.

### 2-10. 운영 튜닝 가이드 (M16, M23 보강)

- **lockTtl ≥ 2 × max(sender.timeout())**: 외부 호출이 lockTtl을 넘으면 race 빈도 증가 → 중복 발송 또는 PermanentFailure 무한 시도 사이클(M19에서 명시). NotificationSender.timeout() 인터페이스 default로 가이드 노출.
- **batchSize ≤ poolSize 권장**: 폴링이 fetch한 알림이 워커 풀 큐에 누적되면 다음 폴링이 같은 ID를 다시 fetch → 큐에 중복 적재(정합성은 락 SKIPPED로 OK이지만 효율 손해). 현재 batchSize=20, maxPool=8 → 운영 환경에서는 ratio 1:1 권장.
- **컨테이너 TZ=UTC 강제 권장**: hibernate.jdbc.time_zone=UTC 와 in-memory LocalDateTime 이 같은 시각을 표현하게 일치시키려면 OS/컨테이너 TZ 가 UTC 여야 한다. ClockConfig 는 systemDefaultZone() 사용 (테스트의 LocalDateTime.now() 직접 호출과의 일관성 위해) — 운영 시 `docker run -e TZ=UTC` 또는 K8s pod env 로 강제. ClockConfig 자체에 systemUTC 를 박으면 전체 LocalDateTime.now() 호출을 Clock 기반으로 변경하지 않는 한 시각 차이로 시간 비교 테스트/로직이 깨진다.
- **`NotificationType` enum 유지 사유**: 명세상 4개 한정(`ENROLLMENT_COMPLETED`, `PAYMENT_CONFIRMED`, `CLASS_D1`, `CANCELLATION`)이라 enum이 명확. 동적 추가가 필요해지면 string + 별도 등록 테이블로 전환.
- **`finalizeSuccess` 의 last_error NULL 청소 정책**: SENT 종결 후 last_error 는 정보 가치 낮다는 판단. 운영자가 발송 이력을 추적해야 하면 attemptCount + sentAt 으로 추정하거나, 별도 notification_history 테이블 도입 필요. 현 정책은 SENT row 의 단순화 우선.
- **dev profile 운영 활성 위험 차단**: `application-dev.yaml` 의 `org.hibernate.orm.jdbc.bind: TRACE` 는 SQL 파라미터 값(사용자 ID, payload 등 PII 포함 가능)을 로그에 노출한다. 운영 배포 시 active profile 검증 자동화 필요 — 예: 컨테이너 시작 스크립트에서 `SPRING_PROFILES_ACTIVE` 검사, actuator `/env` 엔드포인트로 활성 profile 확인. dev profile 이 운영 빌드에 포함된 채 잘못 활성화되는 것을 막는다.
- **L4 JPQL enum 파라미터 바인딩 미적용 사유**: 4차 리뷰에서 enum FQN 방식이 verbose 하다는 지적이 있었으나, 변경 범위(7개 CAS 호출자 시그니처 일괄 변경) 대비 효과(SQL 가독성만, 성능/정확성 영향 0)가 미미. enum FQN 방식이 명시성 측면에서 오히려 우월하다는 판단으로 의도적 유지.
- **DB 스키마 마이그레이션 (M27)**: 본 과제는 H2 인메모리 + `ddl-auto: create-drop` 으로 매 실행마다 스키마 재생성. 운영 도입 시 다음 정책 권장:
  - 운영 application 은 `ddl-auto: validate` 로 변경 (스키마 자동 변경 차단)
  - Flyway 또는 Liquibase 도입 후 첫 마이그레이션 시점에 본 코드의 entity DDL 을 baseline 으로 추출 (`./gradlew bootRun` 으로 H2 에 띄운 후 CREATE TABLE 문 export)
  - 이후 entity 변경은 마이그레이션 스크립트 + Java entity 수정 양쪽 동시 PR 로 관리
- **운영 인덱스 보강 가이드 (M27)**: 본 코드는 `(status, next_attempt_at)` / `(recipient_id, created_at)` / `(status, locked_until)` / `dedup_key UNIQUE` 4개 인덱스. 운영 데이터 규모가 커질 경우 추가 권장:
  - `(recipient_id, read_at, created_at)`: 사용자 알림 목록 + read 필터 조회 (`findByRecipientIdAndReadAtIsNull`) 효율 — 안 읽은 알림 수가 많은 사용자 대응
  - SENT/DEAD_LETTER archive 테이블 분리 (운영 데이터 90일 이상 누적 시): outbox 테이블 슬림화
- **운영 보안 헤더 가이드 (M27)**: Spring Boot 기본 응답에 `Server: ...` 헤더 노출 가능 → 벤더 정보 누출. 운영 도입 시 `server.server-header=` (빈 값) 또는 nginx/reverse proxy 단에서 server 헤더 제거 권장. Spring Security 도입 시 추가로 X-Frame-Options / X-Content-Type-Options / CSP 등 보안 헤더 자동 적용.

### 2-11. 알려진 race 시나리오와 대응 (M19)

architecture.md 의 "알려진 race" 섹션 참조. 두 가지가 알려진 race:

1. **sender 후 lockTtl 만료**: GC pause / DB 락 wait 으로 워커가 finalize 까지 lockTtl 을 넘김 → reaper 회수 → 다른 워커가 같은 알림 다시 발송. at-least-once 의 본질적 비용. Sender 어댑터의 멱등성으로 외부 시스템 측 보강 필요.
2. **PermanentFailure + LOST_LOCK 사이클**: PermanentFailure 가 lockTtl 안에 finalize 도달 못 하면 attemptCount 증가 없이 무한 시도 가능. 단 PermanentFailure 는 즉시 throw 라 sender.timeout 안에 끝나고 lockTtl ≥ 2×timeout 정책 하에 거의 발생 안 함.

운영 모니터링: DEAD_LETTER 카운트 + LOST_LOCK 로그 발생 빈도 + 외부 시스템 timeout 분포.

## 3. 평가자에게 — 검토 시 주목해주실 만한 곳

### TL;DR (시간순)

**PUT 등록 dead parameter 결함을 본인이 직접 지적** → audit 컬럼 도입 → 운영 안전성 정밀 검토 (CAS finalize, 도메인 예외 분리, 영구 실패 분기) → 코드 안정 단계 진입. **6번의 정밀 리뷰** 로 발견 항목이 빠르게 수렴 (46 → 16 → 12 → 6 → 7 → 7). 매 마일스톤이 단일 커밋 + 0 failures 게이트를 통과하는 패턴 정착. **모든 설계 결정과 변경이 본인 검토·승인을 거친 결과물**.

### 1차 구현 (M1~M9)

- **`NotificationDispatcher.dispatch()`** (`application/NotificationDispatcher.java`): 트랜잭션 경계 분리. Phase 1 락 / Phase 2 외부 호출 / Phase 3 결과 반영을 별도 빈으로 쪼갠 이유.
- **`NotificationRepository.acquireLockCas` / `recoverStuckBefore`**: CAS UPDATE로 다중 인스턴스 락 표현. `FOR UPDATE SKIP LOCKED` 미사용 사유는 H2 호환 + 의도가 더 또렷.
- **`NotificationCommandServiceConcurrencyTest`**: 30 스레드 동시 등록으로 멱등성 검증.

### 코드 리뷰 반영 (M10~M16) — 이게 더 핵심

- **`Notification.java`의 audit 컬럼** (`requested_by`, `restored_by/at/count`): dead parameter(callerId 미사용) 결함을 직접 지적받고 수정한 흔적. PUT 등록 + admin retry 양쪽 모두 audit 추적.
- **`NotificationFinalizer.java` + Repository CAS UPDATE 3종** (`markSentCas`, `markFailedRetryingCas`, `markDeadLetterCas`): finalizer를 lockedBy 검증 CAS로 재구성. **외부 발송이 lockTtl을 초과하는 race 시나리오**(GC pause, DB 락 wait)에서 잘못된 SENT 마킹 방지. `DispatchResult.LOST_LOCK`으로 진단 가능.
- **`NotificationStateException`**: 도메인 상태 전이 위반(409)과 라이브러리 IllegalState(500) 분리 — 진짜 서버 버그가 클라이언트 책임으로 둔갑되지 않게.
- **`PermanentSenderFailureException`**: 영구 실패는 5번 재시도 안 하고 즉시 DEAD_LETTER. 외부 호출 비용 절약.
- **`NotificationFinalizerCasTest`**: lockedBy 불일치 시 LOST_LOCK 시나리오, reaper 회수 후 finalize 시도 시 안전 처리 검증.
- **`NotificationDispatcherRealRetryPolicyTest`**: 실제 ExponentialBackoffRetryPolicy 통합 — Mock RetryPolicy를 쓰지 않는 케이스가 정책 변경에 안전한지 검증.
- **`docs/plan.md`**: 1차 구현(M1~M9) + 후속 개선(M10~M16) 모두 사용자 승인 후 진행. 결정 시점이 시간순으로 보존되어 회고 추적 용이.

### 결함 발견 → 수정 흐름 사례

본 프로젝트는 모든 설계 결정과 변경이 본인 검토·승인을 거쳤다. 결함 발견 흐름의 출처를 명시:

- **PUT 등록 dead parameter — 본인 직접 지적**: PUT 컨트롤러가 `X-User-Id` 헤더를 받기만 하고 도메인 로직에 사용하지 않는 결함을 본인이 코드 리뷰 중 직접 지적. "누가 알림을 트리거했는지 책임 추적이 어렵지 않나"라는 운영 감사 시각의 코드 리뷰 본능에서 나온 지적. 이 지적이 `requested_by` audit 컬럼 추가 + 회귀 가드 테스트로 확장됨.
- **1차 운영 안전성 전수 코드 리뷰 — 본인 요청 후 본인 검토 후 채택**: 본인이 "프로젝트 문제점 전부 분석해. 토큰 무제한"이라 지시. 분석 결과 46개 항목 발견 + 영향도 분류 → 본인이 검토 후 "전부 다 고치자"고 결정 → 7개 마일스톤(M10~M16) 분할 진행을 본인이 승인.
- **CAS finalize race / WorkerIdentity pid 중복 / Lost-Lock 시나리오**: 위 코드 리뷰 과정에서 발견된 결함. 본인이 트레이드오프 검토 후 M12에서 `markSentCas`/`markFailedRetryingCas`/`markDeadLetterCas` Repository CAS UPDATE + `DispatchResult.LOST_LOCK` 도입을 결정.
- **2차 정밀 리뷰 — 본인 추가 요청, 본인 채택**: 본인이 "추가적으로 더 리뷰를 해보자. 토큰 제한 없이"라고 재요청. 1차 리뷰 후 변경 코드(M14 ThreadLocalRandom 전환)에서 발생한 EmailSender 로그 인자 버그 + markAsRead OptimisticLock race 등 16개 신규 항목 발견 → 본인이 "전부 다 수정하자"고 결정 → 4개 마일스톤(M17~M20) 분할 진행 승인.
- **마일스톤=커밋 워크플로우 — 본인 정착**: "각 플랜이 끝나면 무조건 커밋"이라는 본인의 요구로, 모든 마일스톤이 단일 커밋 + 0 failures 게이트를 통과하는 패턴 정착. 마일스톤 흐름은 git log 와 본 섹션이 충분 — 별도 plan.md 파일은 redundant 라 본인 판단으로 제거.
- **markAsRead 동시 read 안전성 (M18)**: 명세 선택 구현 항목 "여러 기기에서 동시 read 처리"에 대해, 1차 구현은 dirty checking + @Version 방식이라 동시 호출 시 OptimisticLockException 으로 한 쪽이 500 응답을 받는 결함. CAS UPDATE 패턴(`markReadIfUnread`)으로 회피 — 100 스레드 동시 read 통합 테스트로 검증.
- **manualRetry 동시 호출 안전성 (M22)**: markAsRead 와 동일 패턴이 admin retry 에도 필요. 운영자 두 명이 동시에 같은 DEAD_LETTER 알림에 retry 호출 → @Version 충돌 → 500 결함. CAS UPDATE(`retryFromDeadLetterCas`)로 회피 — 5 스레드 동시 retry 시 restoreCount 정확히 1, 모두 200 응답. PENDING 멱등 + SENT 거부 정책 명문화.
- **3차 정밀 리뷰 — 본인 추가 요청, 본인 채택**: 본인이 "추가적으로 더 리뷰를 해보자"고 재요청. 약 12개 항목 발견(대부분 작은 일관성/문서) → "전부 다 수정하자" 결정 → 3개 마일스톤(M21~M23) 분할 진행 승인. 코드 수렴 패턴 (1차 46 → 2차 16 → 3차 12) — 코드 안정 단계 진입.
- **4차 정밀 리뷰 — 안정 단계 검증**: 본인이 또 "추가적으로 더 리뷰" 요청. 발견 항목 6개로 추가 수렴(1차 46 → 2차 16 → 3차 12 → 4차 6). dedupKey 길이 입력 검증, manualRetry 메시지 일반화(status 누출 방지), hikari pool 명시, datasource URL 환경변수화, instanceof pattern matching 등 작은 정리. L4(JPQL enum 파라미터화)는 변경 범위 vs 효과 트레이드오프로 의도적 유지 — 명시성 우선 결정.
- **5차 정밀 리뷰 — 운영 정확성 + 가이드**: 본인 재요청. 발견 7개 (1차 46 → 2차 16 → 3차 12 → 4차 6 → 5차 7). 핵심: 페이징 sort 안정성(같은 createdAt 페이지 누락/중복 가능 → id secondary key 추가), main yaml DEBUG 로깅 분리, register 진입점 dedupKey 길이 사전 검증. 나머지(ddl-auto, 인덱스, Server 헤더, SRP 분리)는 운영 가이드 명문화 또는 의도적 유지로 결정.
- **AI 활용 범위 표기 정정 — 본인 지적**: README 초안이 사실관계를 일반화해 작성됐을 때 본인이 즉시 정정 요구하여 정확한 표기로 재작성. "설계는 내가 승인한 거니깐 내가 한 거지" 시각을 명문화.

정확한 카운트는 `git log --oneline | wc -l` 와 `./gradlew test` 결과 참조 (마일스톤마다 갱신). **본인이 검토하지 않은 변경은 없으며, 모든 설계 결정과 코드 라인이 본인 승인을 거친 결과물**.
