# BE-C 후속 개선 — 코드 리뷰 반영 플랜 (M10~M16)

## Context

1차 구현(M1~M9) 완료 후, 사용자 지적(PUT 등록의 dead parameter `callerId`)으로 audit 컬럼 `requested_by`를 추가했음. 이어서 전수 코드 리뷰를 진행해 46개 항목 발견:

- 🔴 Critical 2 (어드민 인증/audit 부재, H2 콘솔 운영 노출)
- 🟠 High 10 (운영 정확성, 락/finalizer race, 일관성)
- 🟡 Medium 12 (개선 권장)
- 🟢 Low 11 (코드 품질)
- 📄 Docs 4, 🧪 Test 5, 📦 Build 2

**사용자 요청**: "전부 다" 고침. 변경 범위가 크므로 7개 마일스톤(M10~M16)으로 쪼개고, 각 마일스톤 종료 시 `./gradlew test` 0 failures + 단일 커밋. 사용자가 1차 구현 때 정착시킨 패턴(마일스톤=커밋) 유지.

**핵심 트레이드오프 결정** (auto mode 합리적 가정):
- L8 NotificationType enum 유지 — 명세 4개 타입으로 한정되어 enum이 명확. README 코멘트만 추가
- 모니터링/메트릭(M11 → Actuator)은 본 과제 범위 외, decisions.md 권장 사항만
- JWT/M2M 인증은 본 과제 범위 외, X-User-Id 유지
- Redis 분산 락 도입 안 함 (DB CAS 충분)
- 응답 DTO 분리(L3)는 가볍게 — 단일 DTO에서 운영 진단 필드 제거, 어드민 전용 별도 DTO 신설 안 함
- Spring Data Auditing(M1)으로 `@PrePersist/@PreUpdate` 대체

---

## M10. 보안 / 위생 (Security & Hygiene)

**커버**: C2, B1, B2, L11, L7, M5

### 변경
- **C2**: `application.yaml`의 H2 콘솔을 dev profile로 격리
  - main yaml: `spring.h2.console.enabled=false`
  - 신규 `application-dev.yaml`: `spring.h2.console.enabled=true`, `path: /h2-console`
  - 기본 운영 jar에서는 콘솔 비활성, 로컬 실행 시 `--spring.profiles.active=dev`
- **B1**: build.gradle의 `runtimeOnly 'com.h2database:h2'` 그대로 유지(이미 적절). `spring-boot-h2console`은 자동설정 제공자라 운영 jar에 들어가도 enabled=false면 실질 노출 없음 — 그대로 두되 README에 명시
- **B2**: `developmentOnly 'org.springframework.boot:spring-boot-devtools'` 확인(이미 그러함, 변경 없음)
- **L11**: `HELP.md` 삭제 (Spring Initializr 흔적, 의미 없음)
- **L7**: `ApiErrorResponse.of(...)`가 `LocalDateTime.now()` 직접 호출하는 것을 Clock 빈으로 교체
  - 새 컴포넌트 `ApiErrorResponseFactory(Clock)` 또는 GlobalExceptionHandler가 Clock 주입받아 timestamp를 만들어 ApiErrorResponse 생성자에 전달. 후자가 단순.
- **M5**: `X-User-Id: abc` 같은 비숫자 헤더 변환 실패 시나리오 통합 테스트 추가 — 기대 결과는 400(`MethodArgumentTypeMismatchException` 또는 별도 `MethodArgumentConversionNotSupportedException`)

### 파일
- `src/main/resources/application.yaml`
- `src/main/resources/application-dev.yaml` (신규)
- `src/main/java/com/liveclassassignment/common/web/GlobalExceptionHandler.java`
- `src/main/java/com/liveclassassignment/common/web/ApiErrorResponse.java`
- `HELP.md` (삭제)
- `src/test/java/com/liveclassassignment/notification/web/NotificationControllerIntegrationTest.java` (헤더 변환 실패 케이스 추가)

### 커밋
`chore: harden security defaults and clean dev-only artifacts`

---

## M11. Audit 일관성 (Admin Retry Audit)

**커버**: C1, M4, T2, D1 일부

### 변경
- **도메인 보강** (Notification.java)
  - `restored_by BIGINT NULL`, `restored_at TIMESTAMP NULL`, `restore_count INT NOT NULL DEFAULT 0` 추가
  - `resetForManualRetry(LocalDateTime now, Long restoredBy)` 시그니처 확장
  - restoredBy null 거부 검증
  - restore_count++ 증가, restoredAt 갱신
- **AdminNotificationController.java**
  - `@RequestHeader("X-Admin-Id") Long adminId` 필수
  - `commandService.manualRetry(id, adminId)` 호출
- **NotificationCommandService.manualRetry** 시그니처에 restoredBy 추가
- **NotificationResponse**에 restoredBy/At/Count 필드 추가
- **테스트**
  - 도메인: resetForManualRetry restoredBy null 거부, restore_count 증가 검증
  - admin retry: X-Admin-Id 누락 시 400 (MISSING_HEADER)
  - admin retry 정상 시: response에 restoredBy 포함, DB에 restored_at/count 보존
  - EndToEndScenarioTest에 admin retry → 폴링 워커가 다시 픽업 → SENT 시나리오 추가

### 파일
- `src/main/java/com/liveclassassignment/notification/domain/Notification.java`
- `src/main/java/com/liveclassassignment/notification/application/NotificationCommandService.java`
- `src/main/java/com/liveclassassignment/notification/application/dto/NotificationResponse.java`
- `src/main/java/com/liveclassassignment/notification/web/AdminNotificationController.java`
- `src/test/java/com/liveclassassignment/notification/domain/NotificationTest.java`
- `src/test/java/com/liveclassassignment/notification/web/OptionalEndpointsTest.java`
- `src/test/java/com/liveclassassignment/notification/EndToEndScenarioTest.java`

### 커밋
`feat(notification): admin retry audit and restore tracking`

---

## M12. 운영 정확성 (Operational Correctness)

**커버**: H2, H3, H4, H10, H6, M6

가장 핵심 마일스톤. Sender ↔ Finalizer race를 좁히고 도메인 예외를 분리.

### 변경
- **H2 WorkerIdentity** — `ProcessHandle.current().pid()`로 pid 추출 (Java 9+). hostname 중복 제거
- **H3 NotificationRepository.findDispatchableIds** — `ORDER BY n.nextAttemptAt ASC`로 변경. 인덱스 `(status, next_attempt_at)` 활용 + 시각 도래 빠른 순으로 처리하는 시맨틱이 더 정확
- **H4+H10 Finalizer를 CAS UPDATE로 강화**:
  - 신규 Repository 메서드:
    ```sql
    -- markSentCas: status=PROCESSING AND locked_by=? 일 때만 SENT
    UPDATE Notification SET status=SENT, sent_at=?, locked_by=NULL, locked_until=NULL,
                            last_error=NULL
    WHERE id=? AND status=PROCESSING AND locked_by=?

    -- markFailedRetryingCas: status=PROCESSING AND locked_by=? 일 때만 PENDING + 다음 시각
    UPDATE Notification SET status=PENDING, attempt_count=attempt_count+1,
                            last_error=?, next_attempt_at=?, locked_by=NULL, locked_until=NULL
    WHERE id=? AND status=PROCESSING AND locked_by=?

    -- markDeadLetterCas: status=PROCESSING AND locked_by=? 일 때만 DEAD_LETTER
    UPDATE Notification SET status=DEAD_LETTER, attempt_count=attempt_count+1,
                            last_error=?, locked_by=NULL, locked_until=NULL
    WHERE id=? AND status=PROCESSING AND locked_by=?
    ```
  - Finalizer는 영향 행 0이면 reaper에 의해 회수됐다고 보고 WARN 로그 후 noop (`DispatchResult.SKIPPED` 반환 또는 새 enum value `LOST_LOCK`)
  - 도메인 메서드 (markSent/markFailed)는 그대로 두되, finalizer 안에서 CAS로 직접 SQL 실행. 또는 도메인 메서드를 호출 후 CAS UPDATE로 commit하는 형태. 후자가 도메인 응집성 더 좋음 — `entityManager.flush()` 후 영향 행 검사. 하지만 단순화 위해 CAS Repository 메서드 직접 사용.
- **H6 NotificationStateException 분리**
  - `notification.domain.NotificationStateException extends IllegalStateException` 신설
  - `Notification.markProcessing/markSent/markFailed/resetForManualRetry`의 status 가드 throw가 `NotificationStateException`
  - GlobalExceptionHandler: `NotificationStateException` → 409 (INVALID_STATE), `IllegalStateException` → 500 (INTERNAL_ERROR). 광범위한 IllegalState가 클라이언트 잘못으로 둔갑하던 결함 해소
- **M6 PermanentSenderFailureException**
  - `notification.infrastructure.sender.PermanentSenderFailureException extends SenderFailureException` 신설
  - Dispatcher가 `PermanentSenderFailureException`을 잡으면 즉시 DEAD_LETTER로 finalize (`finalizer.finalizeDeadLetter(id, reason, now)` 신규 메서드)
  - EmailSender mock에 `permanent-failure-rate` 옵션 추가 — 영구 실패 시뮬레이션

### 파일
- `src/main/java/com/liveclassassignment/notification/infrastructure/WorkerIdentity.java`
- `src/main/java/com/liveclassassignment/notification/domain/NotificationRepository.java`
- `src/main/java/com/liveclassassignment/notification/domain/NotificationStateException.java` (신규)
- `src/main/java/com/liveclassassignment/notification/domain/Notification.java`
- `src/main/java/com/liveclassassignment/notification/application/NotificationFinalizer.java`
- `src/main/java/com/liveclassassignment/notification/application/NotificationDispatcher.java`
- `src/main/java/com/liveclassassignment/notification/application/DispatchResult.java` (LOST_LOCK 추가)
- `src/main/java/com/liveclassassignment/notification/infrastructure/sender/PermanentSenderFailureException.java` (신규)
- `src/main/java/com/liveclassassignment/notification/infrastructure/sender/EmailSender.java`
- `src/main/java/com/liveclassassignment/common/web/GlobalExceptionHandler.java`

### 테스트
- WorkerIdentity 형식 단위 테스트 (`pid` 단순 숫자 + uuid)
- Repository 단위 테스트: `markSentCas`가 lockedBy 불일치 시 0 row, 일치 시 1 row
- Finalizer 통합 테스트: reaper가 회수한 row(status=PENDING)에 markSent 시도 → 0 row, status 변경 없음, DispatchResult.LOST_LOCK
- Dispatcher 통합 테스트: PermanentSenderFailureException 던지면 attemptCount=1, status=DEAD_LETTER (재시도 없이)
- 폴링 쿼리 정렬 검증: nextAttemptAt이 빠른 알림이 먼저 픽업되는지

### 커밋
`feat(notification): tighten dispatcher correctness with cas finalize and permanent failure path`

---

## M13. 일관성 정리 (Internal Consistency)

**커버**: H1, H5, H9, M9, M10, L5, L6

### 변경
- **H1 PollingScheduler self-invocation**
  - `fetchCandidates`의 `@Transactional(readOnly = true)` 제거 (SimpleJpaRepository가 자동 처리)
  - `protected` → `private`으로 단순화
- **H5 defaultMaxAttempts 통합**
  - NotificationCommandService에서 `@Value` 제거
  - 생성자에 `NotificationProperties` 주입
  - `properties.retry().maxAttempts()` 사용
- **H9 DispatcherTest @Transactional 제거**
  - `skipped_when_already_locked`의 메서드 레벨 `@Transactional` 제거
  - locker.tryAcquire 결과를 별도 트랜잭션으로 commit한 뒤 dispatch 호출 (실제 운영 시뮬레이션)
- **M9 NotificationProperties.Worker.enabled 필드 추가**
  - record에 `boolean enabled` 추가
  - 검증 로직은 단순 boolean이라 별도 검증 없음
  - yaml의 enabled 키와 매핑 일치
- **M10 AsyncConfig**
  - `@ConditionalOnProperty(prefix="notification.worker", name="enabled", havingValue="true", matchIfMissing=false)` 적용
  - worker 비활성 시 ThreadPoolTaskExecutor 빈도 등록 안 됨 → 메모리 절약
  - 단, `@EnableScheduling`은 별도 빈에서 분리 (스케줄러 자체는 다른 비동기 작업에 쓰일 수 있음)
- **L5 register 트랜잭션 주석 추가**
  - 의도적으로 `@Transactional` 없는 이유 (사전 read + saveAndFlush + catch 후 재read가 각각 별도 트랜잭션이라 race 안전)
- **L6 AdminNotificationController에 @Validated 추가**
  - 일관성

### 파일
- `src/main/java/com/liveclassassignment/notification/infrastructure/scheduler/NotificationPollingScheduler.java`
- `src/main/java/com/liveclassassignment/notification/application/NotificationCommandService.java`
- `src/main/java/com/liveclassassignment/notification/application/NotificationProperties.java`
- `src/main/java/com/liveclassassignment/notification/infrastructure/AsyncConfig.java`
- `src/main/java/com/liveclassassignment/notification/web/AdminNotificationController.java`
- `src/test/java/com/liveclassassignment/notification/application/NotificationDispatcherTest.java`

### 커밋
`refactor(notification): unify configuration sources and clean transactional boundaries`

---

## M14. 도메인 정리 (Domain Cleanup)

**커버**: L1, L2, L3, L4, L9, L10, M1, M2, M8

### 변경
- **L1 dead methods 제거**
  - `Notification.recoverStuck()` — Reaper가 SQL UPDATE 직접 사용. 도메인 메서드 미사용 → 삭제
  - `Notification.isLockExpired(now)`, `Notification.isRead()` — 미사용 → 삭제
  - `NotificationStatus.isTerminal()` — 미사용 → 삭제
- **L2 @Lob 정리**
  - `Notification.payload`, `Notification.renderedBody`의 `@Lob` 제거. `columnDefinition = "TEXT"` 단독.
  - Hibernate 6 호환성 향상
- **L3 응답 DTO 운영 진단 필드 제거 (가볍게)**
  - `NotificationResponse`에서 `lastError`, `attemptCount`, `maxAttempts`, `nextAttemptAt`은 사용자에게 의미 있어 유지
  - 단, 클라이언트 응답에 굳이 노출할 필요 없는 필드(version, locked_by, locked_until)는 지금도 노출 안 함 — 이미 OK. 따라서 L3는 사실상 변경 없음. 보강할 게 있다면 `requestedBy`/`restoredBy` 같은 audit 필드를 별도 admin DTO로 분리 — 그러나 단일 DTO 일관성 우선. 변경 없음으로 결론.
- **L4 ownership 검증 helper 추출**
  - `Notification.assertOwnedBy(callerId)` 도메인 메서드 (NotificationStateException은 부적절. NotificationNotFoundException 던짐)
  - 또는 별도 `NotificationOwnership` 정적 helper. 도메인 응집 위해 도메인 메서드로.
  - QueryService.getOwnedById, CommandService.markAsRead가 helper 호출
- **L9 Jackson null 직렬화**
  - `application.yaml`: `spring.jackson.default-property-inclusion: non_null`
  - 응답 JSON에 null 필드 빠짐 → 응답 크기 감소
  - 테스트 검증 영향: `jsonPath("$.lastError").doesNotExist()` 식으로 변경 필요 가능성
- **L10 미구현 컬럼 명시 강화**
  - README/decisions.md에서 payload/renderedSubject/renderedBody 미사용 컬럼 향후 활용 명시 (이미 어느정도 됨, 보강만)
- **M1 Spring Data Auditing**
  - `@EnableJpaAuditing(dateTimeProviderRef = "auditingDateTimeProvider")` 활성
  - 신규 빈 `auditingDateTimeProvider`가 Clock 사용
  - Notification에서 `@PrePersist`, `@PreUpdate`, onCreate, onUpdate 메서드 제거
  - `@CreatedDate`, `@LastModifiedDate` 어노테이션 + `@EntityListeners(AuditingEntityListener.class)` 적용
- **M2 ThreadLocalRandom**
  - EmailSender의 `Random` 필드 제거
  - `send()` 안에서 `ThreadLocalRandom.current().nextDouble()` 직접 사용
  - 두 번째 생성자(테스트용 Random 주입) 제거 — 테스트는 failureRate 0/1로 결정적으로 검증 가능
- **M8 RegisterNotificationRequest payload 길이 제한**
  - `@Size(max=10000)` 적용 (10KB)
  - 운영 가이드라인: 알림 payload는 메타정보만, 큰 첨부는 외부 URL

### 파일
- `src/main/java/com/liveclassassignment/notification/domain/Notification.java`
- `src/main/java/com/liveclassassignment/notification/domain/NotificationStatus.java`
- `src/main/java/com/liveclassassignment/notification/application/NotificationCommandService.java`
- `src/main/java/com/liveclassassignment/notification/application/NotificationQueryService.java`
- `src/main/java/com/liveclassassignment/notification/application/NotificationNotFoundException.java`
- `src/main/java/com/liveclassassignment/notification/application/dto/RegisterNotificationRequest.java`
- `src/main/java/com/liveclassassignment/notification/infrastructure/sender/EmailSender.java`
- `src/main/java/com/liveclassassignment/common/config/AuditingConfig.java` (신규)
- `src/main/resources/application.yaml`
- 다수 테스트 파일 (Auditing 적용으로 인한 영향)

### 커밋
`refactor(notification): tidy domain artifacts and auditing wiring`

---

## M15. 테스트 보강 (Test Reliability)

**커버**: T1, T4, T5, M12

### 변경
- **T1 실제 RetryPolicy + Dispatcher 통합 테스트**
  - `NotificationDispatcherIntegrationTest` 신규 (또는 기존 테스트 보강)
  - `@MockitoBean RetryPolicy` 사용 안 하고 실제 ExponentialBackoffRetryPolicy + Clock mock으로 시간 이동
  - 첫 실패 후 nextAttemptAt이 정확히 1m 미래로 설정되는지 검증
- **T4 connection pool 명시**
  - `application.yaml`(test): `spring.datasource.hikari.maximum-pool-size: 30`
  - 30 스레드 동시성 테스트가 진짜 race를 일으킬 수 있도록
- **T5 Awaitility 안정성**
  - 5/8/6초 → 10/15/10초로 늘림. CI flakiness 완화
  - pollInterval 100ms → 50ms (더 빨리 검증, 같은 timeout 안에 더 많은 polling)
- **M12 추가 테스트** (M12 단계에서 일부 추가했지만 여기서 보강)
  - 폴링 쿼리 정렬: nextAttemptAt 빠른 순으로 픽업되는지
  - finalizer CAS lost lock 케이스
  - 영구 실패 즉시 DEAD_LETTER

### 파일
- `src/test/java/com/liveclassassignment/notification/application/NotificationDispatcherTest.java` (또는 신규 IntegrationTest)
- `src/test/java/com/liveclassassignment/notification/EndToEndScenarioTest.java`
- `src/test/resources/application.yaml`

### 커밋
`test(notification): strengthen integration coverage for retry, audit and concurrency`

---

## M16. 운영 튜닝 + 문서 갱신 (Tuning & Docs)

**커버**: M7, M11, H7, L8, D1~D4

### 변경
- **M7 Sender timeout 명시**
  - `NotificationSender` 인터페이스에 `default Duration timeout() { return Duration.ofSeconds(30); }` 추가
  - 실제 mock은 즉시 반환이라 효과 없으나, 운영 도입 시 lockTtl과의 관계 명시 가능
  - decisions.md에 lockTtl ≥ 2 × max(sender.timeout()) 가이드 명시
- **M11 batchSize ≈ poolSize 가이드**
  - decisions.md/README에 명시: 배치 크기 = 워커 풀 maxPoolSize와 비슷하게
  - 현재 batchSize=20, maxPool=8 → 큐가 자주 차서 CallerRunsPolicy 트리거됨. 운영 환경 설정 가이드 명시
- **H7 PII 정책**
  - decisions.md에 dedupKey가 access log에 그대로 노출됨을 명시 + redact 정책 권고
- **L8 NotificationType enum 유지 사유**
  - decisions.md에 명시
- **D1 README API 표 갱신**
  - requestedBy, restoredBy/At/Count 필드 응답에 포함됨 명시
  - admin retry는 X-Admin-Id 필요 명시
- **D2 architecture.md 시퀀스 갱신**
  - 등록 흐름에 X-User-Id → requested_by 보존 단계
  - dispatcher CAS finalize 단계 명시
  - 영구 실패 즉시 DEAD_LETTER 분기 추가
- **D3 decisions.md "평가자에게" 갱신**
  - M10~M16 변경사항을 반영
  - 새로 추가된 audit/CAS finalize/permanent failure 코드 위치 안내
- **D4 erd.md 갱신**
  - restored_by, restored_at, restore_count 컬럼 추가
  - 미사용 dead method 제거 흔적 반영
- **README**
  - 마일스톤 카운트 / 테스트 카운트 갱신
  - 미구현 / 추후 과제 섹션 보강

### 파일
- `src/main/java/com/liveclassassignment/notification/infrastructure/sender/NotificationSender.java`
- `README.md`
- `docs/architecture.md`
- `docs/api.md`
- `docs/erd.md`
- `docs/decisions.md`

### 커밋
`docs: refresh architecture and api docs to reflect audit and finalize hardening`

---

## 검증

### 마일스톤별 게이트
각 마일스톤 종료 시:
```bash
./gradlew test
```
- 0 failures, 0 errors 유지
- 새 테스트가 의미 있는 검증을 하는지 확인 (assertion이 가짜로 통과하지 않는지)

### 종합 검증 (M16 종료 시)
```bash
./gradlew clean test
./gradlew bootRun
```

수동 시나리오 (curl):
1. `PUT /notifications/k1` (X-User-Id=7) → 201 + requestedBy=7
2. `PUT /notifications/k1` (X-User-Id=999) → 200 + 여전히 requestedBy=7 (멱등 + 최초 호출자 보존)
3. `GET /notifications/{id}` (X-User-Id=42) → 200, requestedBy=7, recipient_id=42
4. `PATCH /notifications/{id}/read` → 멱등
5. `POST /admin/notifications/{id}/retry` (X-Admin-Id 없이) → 400
6. `POST /admin/notifications/{id}/retry` (X-Admin-Id=1, DEAD_LETTER 자원) → 200 + restoredBy=1, restoreCount=1
7. `PUT /notifications/k2` (X-User-Id: abc) → 400 (TYPE_MISMATCH)
8. dev profile: `bootRun --args='--spring.profiles.active=dev'` → H2 콘솔 접근 가능
9. 기본 profile: H2 콘솔 404

---

## 미반영 / 미구현 (의도적)

- **메트릭/모니터링** (Spring Boot Actuator + Micrometer): 본 과제 범위 외, decisions.md 권장 사항만 명시
- **JWT/M2M 인증**: 본 과제는 X-User-Id 명시 허용. 인증 인프라 도입은 범위 외
- **실 SMTP/SES/FCM 통합**: Mock Sender 유지 + 인터페이스로 미래 대비
- **알림 템플릿 시스템**: payload + renderedSubject/Body 컬럼만 보존 (미사용)
- **분산 락 (Redis)**: 현 DB CAS로 충분 — README 명시
- **NotificationType 동적 등록**: enum 유지 (명세상 4개 한정)

---

## 영향 범위 요약

| 마일스톤 | 변경 파일 수 | 핵심 영향 | 위험도 |
|---|---|---|---|
| M10 | ~6 | 보안 토글, 빌드 위생 | 낮음 |
| M11 | ~7 | 도메인 컬럼 + 시그니처 변경 | 중간 (시그니처 변화 전파) |
| M12 | ~10 | Repository CAS, 예외 계층 | **높음** (트랜잭션/락 동작 변경) |
| M13 | ~6 | 트랜잭션 어노테이션 정리 | 낮음 |
| M14 | ~10 | dead method 삭제, Auditing 도입 | 중간 (테스트 영향) |
| M15 | ~3 | 테스트 보강 | 낮음 |
| M16 | ~6 | 문서 갱신 + 인터페이스 default 메서드 | 낮음 |

**총 7개 커밋, 약 50~60 파일 변경 예상.**

각 마일스톤 끝나면 사용자에게 짧게 보고. M12는 핵심 변경이라 끝난 후 추가 검토 권장.
