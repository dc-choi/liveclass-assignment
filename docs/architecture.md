# 아키텍처 — 비동기 처리 구조 및 재시도 정책

## 1. 전체 흐름 (시퀀스)

```
┌─────────────┐  PUT /notifications/{dedupKey}
│   Client    │ ─────────────────────────────────────┐
└─────────────┘                                       │
                                                      ▼
┌──────────────────────────────────────────────────────────────────┐
│  NotificationController                                          │
│   ├─ @Valid 검증                                                  │
│   └─ commandService.register(dedupKey, req)                      │
└──────────────────────────────────────────────────────────────────┘
                          │
                          ▼
┌──────────────────────────────────────────────────────────────────┐
│  NotificationCommandService.register                             │
│   ├─ findByDedupKey(dedupKey) → 있으면 200 OK + 기존 리소스        │
│   ├─ 없으면 newPending() 후 saveAndFlush                          │
│   └─ DataIntegrityViolation 시 다시 findByDedupKey → 200 OK 회수  │
└──────────────────────────────────────────────────────────────────┘
                          │
                          ▼ INSERT(status=PENDING)
┌──────────────────────────────────────────────────────────────────┐
│  Database (notification 테이블, dedup_key UNIQUE)                  │
└──────────────────────────────────────────────────────────────────┘
                          │
                          │  비동기 폴링 (운영 환경 분리)
                          ▼
┌──────────────────────────────────────────────────────────────────┐
│  NotificationPollingScheduler  @Scheduled fixedDelay              │
│   1) findDispatchableIds(now, batchSize) — read-only              │
│   2) for each id: workerPool.execute(() -> dispatcher.dispatch)   │
└──────────────────────────────────────────────────────────────────┘
                          │
                          ▼  ThreadPoolTaskExecutor (notif-worker-N)
┌──────────────────────────────────────────────────────────────────┐
│  NotificationDispatcher.dispatch(id)                              │
│   ┌──────────────────────────────────────────────────────────┐   │
│   │ Phase 1: locker.tryAcquire(...)        ── 짧은 TX (CAS)   │   │
│   │   UPDATE ... SET status=PROCESSING WHERE id=? AND ...     │   │
│   │   영향 행 수 0이면 SKIPPED 반환 (다른 워커가 가져감)         │   │
│   └──────────────────────────────────────────────────────────┘   │
│   ┌──────────────────────────────────────────────────────────┐   │
│   │ Phase 2: senderRegistry.get(channel).send(notification)   │   │
│   │   ── 트랜잭션 외부 (외부 I/O가 락을 길게 잡지 않게)          │   │
│   │   성공 또는 SenderFailureException 발생                   │   │
│   └──────────────────────────────────────────────────────────┘   │
│   ┌──────────────────────────────────────────────────────────┐   │
│   │ Phase 3: finalizer.finalize{Success,Failure}              │   │
│   │   ── 짧은 TX, markSent or markFailed                      │   │
│   │   실패 시 attemptCount 증가, retryPolicy 로 next_attempt 계산 │
│   │   max 초과면 DEAD_LETTER                                   │   │
│   └──────────────────────────────────────────────────────────┘   │
└──────────────────────────────────────────────────────────────────┘

  + 별도 스케줄: StuckNotificationReaper  @Scheduled fixedDelay
      UPDATE ... SET status=PENDING, locked_*=NULL
      WHERE status=PROCESSING AND locked_until < NOW()
      → 워커 사망/lockTtl 초과 알림을 PENDING 으로 회수, 다음 폴링이 픽업
```

## 2. 상태 전이

```
                     ┌────────── retry (next_attempt_at 도래) ──────────┐
                     ▼                                                  │
PENDING ──pick──► PROCESSING ──ok──► SENT (terminal)                    │
   │                  │                                                  │
   │                  └──fail──► attemptCount++                          │
   │                              │                                      │
   │                              ├─ < max → PENDING + nextAttemptAt ────┘
   │                              └─ ≥ max → DEAD_LETTER (terminal)
   │
   └──reaper(stuck > lockTtl)── PROCESSING → PENDING (재처리, attemptCount 유지)

DEAD_LETTER ──manual retry──► PENDING (attemptCount=0, lastError 보존)
```

| 상태 | 의미 | 누가 진입시키는가 |
|---|---|---|
| PENDING | 발송 대기 (등록 직후 또는 재시도 큐) | 등록 / 실패 후 재시도 / Reaper 회수 / 수동 재시도 |
| PROCESSING | 워커가 락 보유, 발송 시도 중 | Locker.tryAcquire CAS UPDATE |
| SENT | 발송 성공 — 종결 | Finalizer.finalizeSuccess |
| DEAD_LETTER | 재시도 한도 초과 — 수동 개입 대상 | Finalizer.finalizeFailure (attemptCount == maxAttempts) |

## 3. 재시도 정책

### 백오프 시퀀스

```
attempt 1 실패 → next_attempt_at = now + 60s   (1m)
attempt 2 실패 → next_attempt_at = now + 300s  (5m)
attempt 3 실패 → next_attempt_at = now + 900s  (15m)
attempt 4 실패 → next_attempt_at = now + 3600s (1h)
attempt 5 실패 → DEAD_LETTER
```

`application.yaml`에서 `notification.retry.backoff-seconds`로 변경 가능. 인덱스 초과 시 마지막 값 클램프.

### 실패 시 기록

- `last_error`: 예외 클래스 이름 + 메시지 (1000자 truncate)
- `attempt_count`: ++
- `locked_by`, `locked_until`: NULL (락 해제)

### DEAD_LETTER

- 수동 개입 전까지 재시도되지 않음 (폴링 후보에서 제외)
- 운영자가 외부 원인 해결 후 `POST /api/v1/admin/notifications/{id}/retry`로 부활:
  - `attemptCount` 0으로 초기화 (새 시도로 간주)
  - `lastError`는 보존 (직전 실패 사유 추적용)

## 4. 트랜잭션 경계

```
dispatch(id) {                                      // [트랜잭션 없음]
    locker.tryAcquire(id, workerId, lockUntil)      // [TX 1: 짧은 CAS UPDATE]
    if (!acquired) return SKIPPED;

    notification = repository.findById(id)          // [TX 2: read-only, 자동]
    sender.send(notification)                       // [TX 외부: 외부 I/O]

    if (success) finalizer.finalizeSuccess(id)      // [TX 3: 짧은 update]
    else         finalizer.finalizeFailure(id)      // [TX 3: 짧은 update]
}
```

**왜 분리하는가**:
- 외부 I/O(SMTP, SES, HTTP)가 트랜잭션을 길게 잡으면 다른 락이 대기, DB 자원 낭비.
- 외부 호출 도중 예외가 트랜잭션을 롤백시키지 않게 — 우리는 실패도 "기록"으로 남겨야 한다 (last_error).
- self-invocation으로 `@Transactional` AOP가 무력화되는 문제 회피 (Locker, Finalizer는 별도 빈).

## 5. 다중 인스턴스 / 동시성

### 락 획득 (CAS)

```sql
UPDATE notification
SET status = 'PROCESSING', locked_by = ?, locked_until = ?
WHERE id = ?
  AND status = 'PENDING'
  AND next_attempt_at <= NOW()
  AND (locked_until IS NULL OR locked_until < NOW())
```

- 영향 행 수 = 1 → 락 획득
- 영향 행 수 = 0 → 다른 워커가 가져감, 또는 상태가 변경됨 → SKIPPED

이 한 줄이 다중 인스턴스/다중 워커 환경에서 알림 1건당 정확히 1개 워커만 처리하게 보장한다 (DB가 행 단위 잠금을 자동 처리).

`FOR UPDATE SKIP LOCKED`도 동일 효과를 내지만 H2는 부분 지원이며, CAS UPDATE는 모든 RDBMS에서 동일하게 작동.

### Stuck 회수

```sql
UPDATE notification
SET status = 'PENDING', locked_by = NULL, locked_until = NULL
WHERE status = 'PROCESSING' AND locked_until < NOW()
```

- lockTtl(기본 5분) 안에 끝나지 못한 알림은 워커가 죽었다고 가정 → 다른 워커가 픽업할 수 있게 회수.
- `attempt_count`는 증가시키지 않음 — 스턱 vs 진짜 실패 구분이 어려우므로 보수적으로 한 번 더 발송될 가능성을 감수 (at-least-once).

### 서버 재시작 유실 방지

- 모든 알림이 DB에 영속 (인메모리 큐 미사용).
- 재시작 후 폴링 워커가 PENDING 알림을 다시 픽업 → 자연스러운 재시도.
- 서버가 PROCESSING 상태로 죽었어도 lockTtl 만료 후 Reaper가 PENDING으로 복귀.

## 6. 운영 환경 전환 경로

본 구현은 메시지 브로커 없이 outbox + 폴링 워커로 동작하지만, 운영 트래픽 확장 시 다음 경로로 전환 가능:

### Kafka/SQS 도입

- **Outbox 테이블 그대로 유지**.
- 폴링 워커 → Debezium CDC (또는 별도 폴링 Producer)로 교체:
  - notification 테이블의 INSERT/UPDATE를 Kafka 토픽으로 발행
- Consumer가 `Dispatcher.dispatch()` 호출 — Sender 인터페이스 그대로 재사용
- 멱등성, 상태 관리, 재시도 정책 모두 outbox 테이블에 그대로 기록 → 진단 용이

### 외부 SMTP/SES/FCM 도입

- `NotificationSender` 인터페이스 재사용
- `EmailSender` 구현체만 교체 (혹은 Profile로 분기). 인앱 푸시는 `InAppSender` 자리를 FCM/APNs 어댑터로.

### 분산 락 (Redis 등)

- 현 DB CAS로 충분하나, DB 부하 분산이 필요하면 `LockProvider` 인터페이스 추가:
  ```java
  interface LockProvider {
      boolean tryAcquire(String key, Duration ttl);
      void release(String key);
  }
  ```
  Redis/Zookeeper 구현체로 교체 가능. 현 단계에선 over-engineering으로 판단.

## 7. 설정 토글 (application.yaml)

| 키 | 의미 | 기본값 |
|---|---|---|
| `notification.retry.max-attempts` | 최대 재시도 횟수 | 5 |
| `notification.retry.backoff-seconds` | 백오프 시퀀스(초) | [60,300,900,3600,21600] |
| `notification.worker.enabled` | 폴링 워커 + Reaper 활성화 | true (test 환경 기본 false) |
| `notification.worker.poll-interval-ms` | 폴링 주기 | 1000 |
| `notification.worker.batch-size` | 폴링 배치 크기 | 20 |
| `notification.worker.lock-ttl-seconds` | 워커 락 유효 기간 | 300 |
| `notification.reaper.fixed-delay-ms` | Reaper 주기 | 60000 |
| `notification.mock.email.failure-rate` | 이메일 발송 의도적 실패율 (0~1) | 0.0 |
