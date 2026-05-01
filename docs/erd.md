# ERD 및 스키마 설명

## notification 테이블

```
┌──────────────────────────────────────────────────────────────────┐
│                         notification                             │
├──────────────────────────────────────────────────────────────────┤
│ id              BIGINT       PK, AUTO_INCREMENT                  │
│ recipient_id    BIGINT       NOT NULL    ◀── 알림 수신자           │
│ requested_by    BIGINT       NOT NULL    ◀── 등록 호출자 (감사)     │
│ type            VARCHAR(50)  NOT NULL  (enum)                    │
│ channel         VARCHAR(20)  NOT NULL  (enum: EMAIL, IN_APP)     │
│ reference_type  VARCHAR(50)  NULL                                │
│ reference_id    BIGINT       NULL                                │
│ dedup_key       VARCHAR(255) NOT NULL UNIQUE   ◀── 멱등성 강제    │
│ payload         TEXT         NULL    (JSON 문자열)                │
│ rendered_subject VARCHAR(500) NULL                               │
│ rendered_body   TEXT         NULL                                │
│ status          VARCHAR(20)  NOT NULL  (enum)                    │
│ attempt_count   INT          NOT NULL DEFAULT 0                  │
│ max_attempts    INT          NOT NULL DEFAULT 5                  │
│ next_attempt_at TIMESTAMP    NOT NULL    ◀── 폴링 픽업 게이트       │
│ scheduled_at    TIMESTAMP    NULL        ◀── 예약 발송용 (선택)     │
│ last_error      VARCHAR(1000) NULL                               │
│ locked_by       VARCHAR(64)  NULL        ◀── 워커 ID (host:pid)   │
│ locked_until    TIMESTAMP    NULL        ◀── 락 만료, Reaper 기준  │
│ read_at         TIMESTAMP    NULL                                │
│ version         BIGINT       NOT NULL    ◀── @Version 낙관적 락    │
│ created_at      TIMESTAMP    NOT NULL                            │
│ updated_at      TIMESTAMP    NOT NULL                            │
│ sent_at         TIMESTAMP    NULL                                │
└──────────────────────────────────────────────────────────────────┘

인덱스:
  ix_notification_status_next             (status, next_attempt_at)
       ▲ 폴링 핫패스: WHERE status='PENDING' AND next_attempt_at <= now
  ix_notification_recipient_created       (recipient_id, created_at)
       ▲ 사용자 알림 목록 조회 (createdAt DESC)
  ix_notification_status_locked_until     (status, locked_until)
       ▲ Reaper 회수 조회
  uq_notification_dedup_key               UNIQUE (dedup_key)
       ▲ 멱등성 강제 — DB 레벨에서 동시 INSERT 충돌 방지
```

## 컬럼별 설계 의도

### 식별자

- **id**: 서버 부여 PK. 외부에 노출되는 알림 식별자.
- **dedup_key**: 클라이언트가 결정하는 멱등 키. UNIQUE로 동일 이벤트 중복 INSERT 차단. 권장 형식 `{type}:{recipientId}:{eventId}`.

### 라우팅

- **recipient_id**: 수신자(외부 도메인 사용자 ID). 인덱스로 사용자 목록 조회 최적화.
- **requested_by**: 등록 호출자(`X-User-Id` 헤더). 알림을 트리거한 주체 — 시스템 어드민일 수도, 도메인 서비스(결제 등)일 수도. 운영 감사 / 잘못된 알림 추적용. 동일 dedup_key 로 들어온 후속 PUT 호출은 본문 자체가 무시되므로 **최초 등록자만 보존** = 책임자.
- **type**: enum (`ENROLLMENT_COMPLETED`, `PAYMENT_CONFIRMED`, `CLASS_D1`, `CANCELLATION`). VARCHAR로 저장해 enum 추가 시 마이그레이션 부담 최소.
- **channel**: enum (`EMAIL`, `IN_APP`). Sender 라우팅 키.
- **reference_type / reference_id**: 참조 도메인 (예: `ENROLLMENT` + 12345). 추후 알림 → 원본 데이터 추적용.

### 콘텐츠

- **payload**: 렌더링 전 데이터(JSON 문자열). 템플릿 시스템 도입 시 변수 소스.
- **rendered_subject / rendered_body**: 발송 시점에 렌더링된 결과. 템플릿이 바뀌어도 발송된 알림 내용은 보존.

### 상태/시도

- **status**: PENDING / PROCESSING / SENT / DEAD_LETTER. 폴링 인덱스의 첫 번째 컬럼.
- **attempt_count**: 시도 횟수. 실패할 때마다 ++. SENT 시 카운트 증가 없음.
- **max_attempts**: 알림별로 최대 시도 횟수를 다르게 둘 수 있음 (운영 정책 변경이 기존 row에 영향 안 미침).
- **next_attempt_at**: 폴링 픽업의 시각 게이트. 초기값은 등록 시각, 실패 시 `RetryPolicy`로 갱신.
- **scheduled_at**: 예약 발송 시각 (선택 구현). `next_attempt_at`을 미래로 두는 방식으로 자연스럽게 작동.
- **last_error**: 마지막 실패 사유 (1000자 truncate). 운영 진단용.

### 락 / 동시성

- **locked_by**: 락을 보유한 워커 ID (`host:pid#uuid8`). 어떤 인스턴스가 락을 잡고 있는지 추적.
- **locked_until**: 락 만료 시각. `now + lockTtl(기본 5분)`. Reaper의 회수 기준.
- **version**: `@Version` 낙관적 락 컬럼. CAS UPDATE 시 일관성 보강.

### 사용자 인터랙션

- **read_at**: 인앱 읽음 처리 시각. `markRead`가 첫 호출에만 설정 → 멱등.

### Audit

- **created_at**, **updated_at**, **sent_at**: 표준 감사 컬럼. JPA `@PrePersist/@PreUpdate`로 자동 관리.

## 인덱스 전략

| 인덱스 | 쿼리 | 카디널리티 |
|---|---|---|
| `(status, next_attempt_at)` | `findDispatchableIds`: status=PENDING + next_attempt_at <= now | 매우 자주, 핫 |
| `(recipient_id, created_at)` | 사용자 알림 목록, createdAt DESC | 사용자별 분산 |
| `(status, locked_until)` | Reaper: status=PROCESSING + locked_until < now | 상대적으로 적음 |
| UNIQUE `(dedup_key)` | 등록 시 충돌 검사 | 고유 |

운영 데이터 규모에 따라 `attempt_count` 기반 분석 쿼리를 위한 추가 인덱스를 고려할 수 있으나, 본 과제에서는 기본 4개로 충분.

## DDL (Hibernate 자동 생성)

```sql
CREATE TABLE notification (
    id BIGINT NOT NULL AUTO_INCREMENT,
    recipient_id BIGINT NOT NULL,
    type VARCHAR(50) NOT NULL,
    channel VARCHAR(20) NOT NULL,
    reference_type VARCHAR(50),
    reference_id BIGINT,
    dedup_key VARCHAR(255) NOT NULL,
    payload TEXT,
    rendered_subject VARCHAR(500),
    rendered_body TEXT,
    status VARCHAR(20) NOT NULL,
    attempt_count INT NOT NULL,
    max_attempts INT NOT NULL,
    next_attempt_at TIMESTAMP NOT NULL,
    scheduled_at TIMESTAMP,
    last_error VARCHAR(1000),
    locked_by VARCHAR(64),
    locked_until TIMESTAMP,
    read_at TIMESTAMP,
    version BIGINT NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    sent_at TIMESTAMP,
    PRIMARY KEY (id),
    CONSTRAINT uq_notification_dedup_key UNIQUE (dedup_key)
);

CREATE INDEX ix_notification_status_next ON notification (status, next_attempt_at);
CREATE INDEX ix_notification_recipient_created ON notification (recipient_id, created_at);
CREATE INDEX ix_notification_status_locked_until ON notification (status, locked_until);
```

## 향후 확장

- **notification_template** (선택 구현 미진행):
  - `(id, type, channel, subject_template, body_template)`
  - `(type, channel)` UNIQUE
  - 등록 시점에 템플릿 + payload로 렌더링 → `rendered_subject/body`에 보관
- **notification_history** (감사 강화 시):
  - 각 시도의 결과/사유를 별도 테이블에 보관 — 현재는 `attempt_count` + `last_error`만으로 최소 보관 중
- **파티셔닝** (대규모):
  - 운영 알림 보관 정책에 따라 월별 파티션 또는 SENT 알림 별도 아카이브 테이블 분리
