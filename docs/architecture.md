# 아키텍처 — 비동기 처리 구조 및 재시도 정책

## 1. 전체 흐름 (시퀀스)

```
┌─────────────┐  PUT /notifications/{dedupKey}  + X-User-Id
│   Client    │ ─────────────────────────────────────┐
└─────────────┘                                       │
                                                      ▼
┌──────────────────────────────────────────────────────────────────┐
│  NotificationController                                          │
│   ├─ @Valid 검증 (recipientId, type, channel, payload≤10KB)        │
│   └─ commandService.register(dedupKey, callerId, request)        │
└──────────────────────────────────────────────────────────────────┘
                          │
                          ▼
┌──────────────────────────────────────────────────────────────────┐
│  NotificationCommandService.register                             │
│   ├─ findByDedupKey(dedupKey) → 있으면 200 OK + 기존 리소스        │
│   │       (requested_by 는 최초 등록자만 보존 = 책임자)             │
│   ├─ 없으면 newPending(recipientId, requestedBy, ...) 후           │
│   │       saveAndFlush                                            │
│   └─ DataIntegrityViolation 시 다시 findByDedupKey → 200 OK 회수  │
└──────────────────────────────────────────────────────────────────┘
                          │  INSERT(status=PENDING, requested_by=callerId)
                          ▼
┌──────────────────────────────────────────────────────────────────┐
│  Database (notification 테이블)                                    │
│  • dedup_key UNIQUE — 동시 INSERT 충돌 차단                        │
│  • requested_by NOT NULL — audit 영구 보존                          │
└──────────────────────────────────────────────────────────────────┘
                          │
                          │  비동기 폴링 (운영 환경 분리)
                          ▼
┌──────────────────────────────────────────────────────────────────┐
│  NotificationPollingScheduler  @Scheduled fixedDelay              │
│   1) findDispatchableIds(now, batchSize)                          │
│      ORDER BY next_attempt_at ASC — 시각 도래 빠른 순              │
│      (인덱스 (status, next_attempt_at) WHERE+ORDER 모두 활용)       │
│   2) for each id: workerPool.execute(() -> dispatcher.dispatch)   │
└──────────────────────────────────────────────────────────────────┘
                          │
                          ▼  ThreadPoolTaskExecutor (notif-worker-N)
┌──────────────────────────────────────────────────────────────────┐
│  NotificationDispatcher.dispatch(id)                              │
│   ┌──────────────────────────────────────────────────────────┐   │
│   │ Phase 1: locker.tryAcquire(id, workerId, lockUntil)      │   │
│   │   ── 짧은 TX (CAS UPDATE: status=PENDING & 시각 도래 &     │   │
│   │             lock 만료)                                    │   │
│   │   영향 행 0이면 SKIPPED 반환                                │   │
│   └──────────────────────────────────────────────────────────┘   │
│   ┌──────────────────────────────────────────────────────────┐   │
│   │ Phase 2: senderRegistry.get(channel).send(notification)   │   │
│   │   ── 트랜잭션 외부 (외부 I/O 가 락을 길게 잡지 않게)         │   │
│   │   가능한 결과:                                              │   │
│   │     • 성공 → finalizeSuccess                              │   │
│   │     • SenderFailureException → finalizeFailure (재시도)    │   │
│   │     • PermanentSenderFailureException → finalizePermanent │   │
│   │       (즉시 DEAD_LETTER, 5번 재시도 비용 절약)                 │   │
│   └──────────────────────────────────────────────────────────┘   │
│   ┌──────────────────────────────────────────────────────────┐   │
│   │ Phase 3: finalizer (CAS UPDATE)                           │   │
│   │   ── 짧은 TX, lockedBy 일치 시에만 commit                  │   │
│   │   영향 행 0이면 LOST_LOCK (reaper 가 회수했거나 다른 워커)   │   │
│   │   • finalizeSuccess: status=SENT, sentAt 갱신              │   │
│   │   • finalizeFailure: attempt+1, retry/DEAD_LETTER 분기      │   │
│   │   • finalizePermanentFailure: attempt+1, 즉시 DEAD_LETTER   │   │
│   └──────────────────────────────────────────────────────────┘   │
└──────────────────────────────────────────────────────────────────┘

  + 별도 스케줄: StuckNotificationReaper  @Scheduled fixedDelay
      UPDATE ... SET status=PENDING, locked_*=NULL
      WHERE status=PROCESSING AND locked_until < NOW()
      → 워커 사망/lockTtl 초과 알림을 PENDING 으로 회수, 다음 폴링이 픽업

  + 어드민 부활: POST /admin/.../retry  + X-Admin-Id
      DEAD_LETTER → PENDING (attemptCount=0, restored_by 갱신, restore_count++)
      → 폴링 워커가 픽업해 재발송
```

## 2. 상태 전이

```
                     ┌────────── retry (next_attempt_at 도래) ──────────┐
                     ▼                                                  │
PENDING ──pick──► PROCESSING ──ok──► SENT (terminal)                    │
   │                  │                                                  │
   │                  ├──fail──► attempt+1                               │
   │                  │           ├─ < max → PENDING (next_attempt_at 갱신)─┘
   │                  │           └─ ≥ max → DEAD_LETTER
   │                  │
   │                  └──permanent fail──► attempt+1, DEAD_LETTER (즉시)
   │
   └──reaper(stuck > lockTtl)── PROCESSING → PENDING (재처리, attemptCount 유지)

DEAD_LETTER ──admin retry──► PENDING (attemptCount=0,
                                    restored_by/at 갱신, restore_count++)
```

## 3. 트랜잭션 경계

```
dispatch(id) {                                      // [트랜잭션 없음]
    locker.tryAcquire(id, workerId, lockUntil)      // [TX 1: CAS UPDATE]
    if (!acquired) return SKIPPED;

    notification = repository.findById(id)          // [자동 read TX]
    sender.send(notification)                       // [TX 외부: 외부 I/O]

    if (success) finalizer.finalizeSuccess(...)     // [TX 3: CAS UPDATE]
    else if (permanent) finalizePermanentFailure(.) // [TX 3: CAS UPDATE]
    else finalizeFailure(...)                       // [TX 3: CAS UPDATE]
}
```

**왜 분리하는가**:
- 외부 I/O가 트랜잭션을 길게 잡으면 다른 락이 대기, DB 자원 낭비
- 외부 호출 도중 예외가 트랜잭션을 롤백시키지 않게 — 실패도 "기록"으로 남김
- self-invocation으로 `@Transactional` AOP가 무력화되는 문제 회피
- **CAS finalize**: lockedBy 일치 시에만 commit → reaper가 회수한 row나 다른 워커가 가져간 row에 잘못된 markSent 방지 (M12)

## 4. 다중 인스턴스 / 동시성

### 락 획득 (CAS)

```sql
UPDATE notification
SET status = 'PROCESSING', locked_by = ?, locked_until = ?
WHERE id = ?
  AND status = 'PENDING'
  AND next_attempt_at <= NOW()
  AND (locked_until IS NULL OR locked_until < NOW())
```

### Finalize (CAS, M12 도입)

```sql
-- success
UPDATE notification SET status='SENT', sent_at=?, locked_*=NULL, last_error=NULL
WHERE id=? AND status='PROCESSING' AND locked_by=?

-- failure (retry 가능)
UPDATE notification SET status='PENDING', attempt_count=attempt_count+1,
                        last_error=?, next_attempt_at=?, locked_*=NULL
WHERE id=? AND status='PROCESSING' AND locked_by=?

-- failure (한도 초과 또는 영구)
UPDATE notification SET status='DEAD_LETTER', attempt_count=attempt_count+1,
                        last_error=?, locked_*=NULL
WHERE id=? AND status='PROCESSING' AND locked_by=?
```

영향 행 0이면 `DispatchResult.LOST_LOCK` — 두 워커가 같은 row를 처리하다 한 쪽이 reaper에 의해 락 해제된 후 finalize를 시도한 케이스.

## 5. 재시도 정책

### 백오프 시퀀스

```
attempt 1 실패 → next_attempt_at = now + 60s   (1m)
attempt 2 실패 → next_attempt_at = now + 300s  (5m)
attempt 3 실패 → next_attempt_at = now + 900s  (15m)
attempt 4 실패 → next_attempt_at = now + 3600s (1h)
attempt 5 실패 → DEAD_LETTER
```

`application.yaml`의 `notification.retry.backoff-seconds`로 변경 가능.

### 영구 실패 즉시 DEAD_LETTER

`PermanentSenderFailureException` (예: SMTP 4xx 잘못된 수신자)을 던지면 attemptCount만 1 증가하고 즉시 DEAD_LETTER. 운영자가 외부 원인 해결 후 admin retry로 부활시킬 수 있음.

### Stuck Reaper

`PROCESSING` + `lockedUntil` 만료된 row를 PENDING으로 회수. `attempt_count`는 증가시키지 않음 — 스턱이 진짜 실패가 아닐 수 있고 구분 불가능. 보수적으로 한 번 더 발송될 가능성 감수 (**at-least-once**).

### 알려진 race: sender 후 lockTtl 만료

```
T+0    워커A  락 획득 (lockTtl=5분)
T+1    워커A  sender.send() 성공
T+5분  GC pause / DB 락 wait → reaper 가 PENDING 으로 회수
T+5.1  워커B 락 획득 → sender.send() 다시 호출  ← 두 번째 발송!
T+5.5  워커A 깨어남 → finalizer.finalizeSuccess CAS
       lockedBy 불일치 → 영향 0 → LOST_LOCK 반환, 상태 변경 없음
```

워커B가 commit 마치고 워커A가 LOST_LOCK으로 빠지면 정합성은 유지. 단 외부에는 메일/푸시가 두 번 발송될 수 있음 — Sender 어댑터가 멱등하거나(이메일 message-id 중복 차단 등) 클라이언트가 멱등 처리 필요. 운영 시 lockTtl ≥ 2 × max(sender.timeout()) 권장.

### 알려진 race: PermanentFailure + LOST_LOCK 사이클

```
T+0    워커A  락 획득
T+1    워커A  sender.send() → PermanentSenderFailureException
T+5분  GC pause → reaper 가 PENDING 으로 회수 (attemptCount 그대로)
T+5.1  워커B 락 획득 → sender.send() → 또 PermanentSenderFailureException
T+5.2  워커B finalizePermanentFailure CAS → DEAD_LETTER (attemptCount + 1)
T+5.5  워커A 깨어남 → finalizePermanentFailure CAS → lockedBy 불일치 → LOST_LOCK
```

이 시나리오의 위험: 워커A가 lockTtl 안에 finalize 도달 못 하면 PermanentFailure 가 attemptCount 증가 없이 lockTtl 간격으로 무한 시도될 수 있음 (워커B/C/...). 단 PermanentFailure 는 보통 즉시 throw(외부 시스템 4xx)이므로 sender.timeout 안에 끝남 → lockTtl(=300s) ≥ 2 × sender.timeout(=30s) 인 한 발생 빈도 매우 낮음.

운영 가이드:
- `lockTtl ≥ 2 × max(sender.timeout())` 강제
- DEAD_LETTER 카운트 메트릭 모니터링 (이상 증가 시 외부 시스템 영구 실패 신호)
- 본 race 가 발견되면 외부 시스템 응답 시간 검토 → sender 구현체에서 더 명시적 timeout 적용

## 6. 운영 환경 전환 경로

### Kafka/SQS 도입

- **Outbox 테이블 그대로 유지**.
- 폴링 워커 → Debezium CDC + Kafka Producer/Consumer로 교체:
  - notification 테이블의 INSERT/UPDATE를 Kafka 토픽으로 발행
- Consumer가 `Dispatcher.dispatch()` 호출 — Sender 인터페이스 그대로 재사용

### 외부 SMTP/SES/FCM 도입

- `NotificationSender` 인터페이스 재사용. 새 default 메서드 `timeout()`이 lockTtl 산정 가이드 제공.
- 채널 추가: enum + Sender 구현체만.

### 분산 락 (Redis)

- 현 DB CAS로 충분. 도입 시 `LockProvider` 인터페이스 추가.

## 7. 도메인 예외 분리 (M12)

| 예외 | HTTP | 의미 |
|---|---|---|
| `NotificationStateException` | 409 INVALID_STATE | 도메인 상태 전이 가드 위반 (클라이언트 잘못) |
| 일반 `IllegalStateException` | 500 INTERNAL_ERROR | 라이브러리 내부 / 서버 버그 |
| `NotificationNotFoundException` | 404 NOTIFICATION_NOT_FOUND | 존재 X 또는 소유자 아님 |

광범위한 `IllegalStateException`을 모두 409로 둔갑시키던 결함 해소 — 진짜 서버 버그가 클라이언트 잘못으로 보이지 않게 분리.

## 8. 설정 토글 (application.yaml)

| 키 | 의미 | 기본값 |
|---|---|---|
| `notification.retry.max-attempts` | 최대 재시도 횟수 | 5 |
| `notification.retry.backoff-seconds` | 백오프 시퀀스(초) | [60,300,900,3600,21600] |
| `notification.worker.enabled` | 폴링 워커 + Reaper + 워커 풀 활성 | true (test 환경 기본 false) |
| `notification.worker.poll-interval-ms` | 폴링 주기 | 1000 |
| `notification.worker.batch-size` | 폴링 배치 크기 | 20 (운영 권장: ≈ poolSize) |
| `notification.worker.lock-ttl-seconds` | 워커 락 유효 기간 | 300 (≥ 2 × sender.timeout) |
| `notification.reaper.fixed-delay-ms` | Reaper 주기 | 60000 |
| `notification.mock.email.failure-rate` | 이메일 발송 의도적 실패율 | 0.0 |
| `spring.h2.console.enabled` | H2 콘솔 (운영 비활성, dev profile 활성) | false |
