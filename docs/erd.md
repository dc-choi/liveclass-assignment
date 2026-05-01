# ERD 및 스키마 설명

## notification 테이블

```
┌──────────────────────────────────────────────────────────────────┐
│                         notification                             │
├──────────────────────────────────────────────────────────────────┤
│ id              BIGINT       PK, AUTO_INCREMENT                  │
│ recipient_id    BIGINT       NOT NULL    ◀── 알림 수신자           │
│ requested_by    BIGINT       NOT NULL    ◀── 등록 호출자 (audit)   │
│ type            VARCHAR(50)  NOT NULL  (enum)                    │
│ channel         VARCHAR(20)  NOT NULL  (enum: EMAIL, IN_APP)     │
│ reference_type  VARCHAR(50)  NULL                                │
│ reference_id    BIGINT       NULL                                │
│ dedup_key       VARCHAR(255) NOT NULL UNIQUE   ◀── 멱등성 강제    │
│ payload         TEXT         NULL    (JSON 문자열, 10KB max)      │
│ rendered_subject VARCHAR(500) NULL    (미사용 — 템플릿 도입 자리)  │
│ rendered_body   TEXT         NULL     (미사용 — 템플릿 도입 자리)  │
│ status          VARCHAR(20)  NOT NULL  (enum)                    │
│ attempt_count   INT          NOT NULL DEFAULT 0                  │
│ max_attempts    INT          NOT NULL DEFAULT 5                  │
│ next_attempt_at TIMESTAMP    NOT NULL    ◀── 폴링 픽업 게이트       │
│ scheduled_at    TIMESTAMP    NULL        ◀── 예약 발송 시각 (선택)   │
│ last_error      VARCHAR(1000) NULL                               │
│ locked_by       VARCHAR(64)  NULL        ◀── 워커 ID (host:pid#uuid)│
│ locked_until    TIMESTAMP    NULL        ◀── 락 만료, Reaper 기준  │
│ read_at         TIMESTAMP    NULL                                │
│ restored_by     BIGINT       NULL        ◀── DEAD_LETTER 부활자    │
│ restored_at     TIMESTAMP    NULL                                │
│ restore_count   INT          NOT NULL DEFAULT 0  ◀── 부활 누적     │
│ version         BIGINT       NOT NULL    ◀── @Version 낙관적 락    │
│ created_at      TIMESTAMP    NOT NULL    (@CreatedDate)          │
│ updated_at      TIMESTAMP    NOT NULL    (@LastModifiedDate)     │
│ sent_at         TIMESTAMP    NULL                                │
└──────────────────────────────────────────────────────────────────┘

인덱스:
  ix_notification_status_next             (status, next_attempt_at)
       ▲ 폴링 핫패스: WHERE status=PENDING AND next_attempt_at<=now
         ORDER BY next_attempt_at ASC — WHERE + ORDER 모두 인덱스 활용
  ix_notification_recipient_created       (recipient_id, created_at)
       ▲ 사용자 알림 목록 (createdAt DESC)
  ix_notification_status_locked_until     (status, locked_until)
       ▲ Reaper 회수 조회 (status=PROCESSING AND locked_until<now)
  uq_notification_dedup_key               UNIQUE (dedup_key)
       ▲ 멱등성 강제 — DB 레벨에서 동시 INSERT 충돌 방지
```

## 컬럼별 설계 의도

### 식별자

- **id**: 서버 부여 PK
- **dedup_key**: 클라이언트가 결정하는 멱등 키. UNIQUE로 동시 INSERT 차단

### 라우팅 + 수신자

- **recipient_id**: 수신자(외부 도메인 사용자 ID)
- **requested_by**: 등록 호출자(`X-User-Id`). 알림을 트리거한 주체 — 시스템 어드민일 수도, 도메인 서비스(결제 등)일 수도. 동일 dedup_key 후속 PUT 호출은 본문 무시되므로 **최초 등록자만 보존** = 책임자
- **type / channel**: enum, VARCHAR로 저장 (enum 추가 시 마이그레이션 부담 최소)
- **reference_type / reference_id**: 참조 도메인 (선택, 추적용)

### 콘텐츠

- **payload**: 렌더링 전 데이터. 10KB 제한 (큰 첨부는 외부 URL 참조)
- **rendered_subject / rendered_body**: 템플릿 도입 시 활용 (현 미사용)

### 상태/시도

- **status**: PENDING / PROCESSING / SENT / DEAD_LETTER
- **attempt_count**: ++ on each send failure. 성공/스턱 회수 시 증가 안 됨
- **max_attempts**: 알림별 정책 (운영 변경이 기존 row 영향 안 줌)
- **next_attempt_at**: 폴링 픽업 시각 게이트
- **scheduled_at**: 예약 발송 (선택). **원래 예약된 시각** — 첫 시도 게이트로만 의미 있음. 실패 후 재시도 시 `next_attempt_at` 만 백오프로 갱신되고 `scheduled_at` 은 보존되어 "이 알림이 언제 예약됐었는가"를 추적 가능. 폴링 게이트는 `next_attempt_at` 만 검사함.
- **last_error**: 최근 실패 사유 (1000자 truncate)

### 락 / 동시성

- **locked_by**: 워커 ID (`host:pid#uuid8`). `ProcessHandle.current().pid()` 기반 — hostname 중복 없는 깔끔한 형식
- **locked_until**: 락 만료 시각. Reaper의 회수 기준
- **version**: `@Version` 낙관적 락. CAS UPDATE의 보강

### Audit (M11/M12)

- **requested_by**: 등록 시점 호출자 (X-User-Id) — NOT NULL, 책임 추적
- **restored_by**: DEAD_LETTER 부활 호출자 (X-Admin-Id) — 부활 이력 추적용
- **restored_at**: 가장 최근 부활 시각
- **restore_count**: 부활 누적 횟수. 같은 알림이 반복 부활/실패하면 외부 원인 의심 신호

### 사용자 인터랙션

- **read_at**: 인앱 읽음 시각. 첫 호출에만 set (멱등)

### Audit 시각 (자동)

- **created_at**: `@CreatedDate` — Spring Data JPA Auditing 자동
- **updated_at**: `@LastModifiedDate` — 자동
- **sent_at**: 도메인 메서드 `markSent`에서 set

## 인덱스 전략

| 인덱스 | 쿼리 | 비고 |
|---|---|---|
| `(status, next_attempt_at)` | 폴링 핫패스 | WHERE + ORDER BY 모두 활용 |
| `(recipient_id, created_at)` | 사용자 목록 | createdAt DESC |
| `(status, locked_until)` | Reaper 회수 | |
| UNIQUE `(dedup_key)` | 등록 충돌 검사 | |

## 향후 확장

- **notification_template**: `(id, type, channel, subject_template, body_template)` + UNIQUE `(type, channel)`
- **notification_history** (감사 강화): 시도별 결과 별도 테이블 — 현재는 `attempt_count + last_error` + `restore_*`로 최소 보관
- **파티셔닝**: 운영 데이터 규모에 따라 `created_at` 월별 파티션 또는 SENT 알림 archive 테이블
