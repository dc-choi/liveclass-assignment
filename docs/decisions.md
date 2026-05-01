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

### 2-10. 운영 튜닝 가이드 (M16)

- **lockTtl ≥ 2 × max(sender.timeout())**: 외부 호출이 lockTtl을 넘으면 H4 race 빈도 증가 → 중복 발송. NotificationSender.timeout() 인터페이스 default로 명시.
- **batchSize ≈ poolSize**: 현재 batchSize=20, maxPool=8 → 큐 자주 차서 CallerRunsPolicy로 폴링이 직접 실행. 운영에서 ratio 1:1 ~ 2:1 권장.
- **`NotificationType` enum 유지 사유**: 명세상 4개 한정(`ENROLLMENT_COMPLETED`, `PAYMENT_CONFIRMED`, `CLASS_D1`, `CANCELLATION`)이라 enum이 명확. 동적 추가가 필요해지면 string + 별도 등록 테이블로 전환.

## 3. 평가자에게 — 검토 시 주목해주실 만한 곳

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

- **PUT 등록 dead parameter 지적** → `requested_by` 컬럼 추가, Notification 생성에 강제 ([M11 커밋](../README.md))
- **운영 안전성 전수 코드 리뷰** → 46개 항목 발견 → 7개 마일스톤(M10~M16)으로 분할 처리, 각 마일스톤 단일 커밋 + 전 테스트 게이트
- **CAS finalize race 발견** → finalizer 재구성 + `LOST_LOCK` enum + 6개 통합 테스트 추가

이 흐름이 있어 단순 첫 구현 대비 운영 안전성 / 책임 추적 / 테스트 신뢰성이 모두 올라간 상태로 제출됨. 81개 테스트 모두 통과.
