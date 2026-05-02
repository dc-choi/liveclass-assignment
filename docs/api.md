# API 명세 및 샘플

| API | 헤더 |
|---|---|
| `/api/v1/notifications/...` | `X-User-Id` (호출자) 필수 |
| `/api/v1/admin/notifications/...` | `X-Admin-Id` (어드민 호출자) 필수 |

## 1. 알림 등록 (멱등)

`PUT /api/v1/notifications/{dedupKey}`

`dedupKey`는 클라이언트가 결정. 권장 형식 `{type}:{recipientId}:{eventId}`. **최대 255자** (DB 컬럼 한계, 초과 시 400 ILLEGAL_ARGUMENT).

### 요청

```bash
curl -i -X PUT 'http://localhost:8080/api/v1/notifications/enrollment-completed:42:e-1' \
  -H 'X-User-Id: 1' \
  -H 'Content-Type: application/json' \
  -d '{
    "recipientId": 42,
    "type": "ENROLLMENT_COMPLETED",
    "channel": "EMAIL",
    "referenceType": "ENROLLMENT",
    "referenceId": 999,
    "payload": "{\"className\":\"Spring Basics\"}",
    "maxAttempts": 5,
    "scheduledAt": null
  }'
```

### 응답 (첫 등록)

```http
HTTP/1.1 201 Created
Content-Type: application/json

{
  "id": 1,
  "dedupKey": "enrollment-completed:42:e-1",
  "recipientId": 42,
  "requestedBy": 1,
  "type": "ENROLLMENT_COMPLETED",
  "channel": "EMAIL",
  "referenceType": "ENROLLMENT",
  "referenceId": 999,
  "status": "PENDING",
  "attemptCount": 0,
  "maxAttempts": 5,
  "nextAttemptAt": "2026-05-01T10:30:00",
  "restoreCount": 0,
  "createdAt": "2026-05-01T10:30:00",
  "updatedAt": "2026-05-01T10:30:00"
}
```

(null 필드는 응답에서 제외 — `spring.jackson.default-property-inclusion=non_null`. `scheduledAt`, `sentAt`, `readAt`, `lastError`, `restoredBy`, `restoredAt`은 등록 직후엔 null이라 보이지 않음.)

### 응답 (동일 키 재호출)

```http
HTTP/1.1 200 OK
```

본문은 첫 응답과 동일. **`requestedBy`는 최초 등록자가 그대로 보존**(이후 호출자가 다른 X-User-Id를 보내도 무시 — "최초 호출자 = 책임자"). 본문의 type/channel/recipient 변경 시도 모두 무시.

### 검증 실패

```http
HTTP/1.1 400 Bad Request

{
  "timestamp": "2026-05-01T10:30:00",
  "status": 400,
  "code": "VALIDATION_FAILED",
  "message": "request validation failed",
  "fieldErrors": [
    { "field": "type", "message": "must not be null" }
  ]
}
```

### X-User-Id 변환 실패

```http
HTTP/1.1 400 Bad Request

{ "code": "TYPE_MISMATCH", "message": "invalid value for parameter 'callerId'", ... }
```

## 2. 알림 단건 조회

`GET /api/v1/notifications/{id}`

호출자(`X-User-Id`) ≠ 알림 수신자면 404 — 소유자가 아니면 알림 존재 자체를 숨김.

```bash
curl -i 'http://localhost:8080/api/v1/notifications/1' \
  -H 'X-User-Id: 42'
```

```json
{
  "id": 1,
  "dedupKey": "enrollment-completed:42:e-1",
  "recipientId": 42,
  "requestedBy": 1,
  "type": "ENROLLMENT_COMPLETED",
  "channel": "EMAIL",
  "status": "SENT",
  "attemptCount": 0,
  "maxAttempts": 5,
  "sentAt": "2026-05-01T10:30:02",
  "restoreCount": 0,
  "createdAt": "2026-05-01T10:30:00",
  "updatedAt": "2026-05-01T10:30:02"
}
```

## 3. 사용자 알림 목록

`GET /api/v1/notifications?read={bool}&page={n}&size={n}`

- `read`: 생략 시 모두, `true`/`false`로 읽음/안읽음
- `page`: 0-based, 기본 0
- `size`: 1~100, 기본 20
- 정렬: `createdAt DESC`

```bash
curl -s 'http://localhost:8080/api/v1/notifications?read=false&page=0&size=10' \
  -H 'X-User-Id: 42' | jq
```

```json
{
  "items": [ { "id": 5, "status": "SENT", ... } ],
  "page": 0,
  "size": 10,
  "totalElements": 7,
  "totalPages": 1,
  "hasNext": false
}
```

## 4. 읽음 처리 (멱등)

`PATCH /api/v1/notifications/{id}/read`

```bash
curl -i -X PATCH 'http://localhost:8080/api/v1/notifications/5/read' \
  -H 'X-User-Id: 42'
```

첫 호출 시 `readAt` 기록. 이후 호출은 200 + 기존 `readAt` 유지.

**멀티 디바이스 동시 read 안전성**: CAS UPDATE(`WHERE id=? AND recipient_id=? AND read_at IS NULL`)로 처리. 100개 동시 요청에서도 한 트랜잭션만 영향 1, 나머지는 영향 0 — 모두 200 응답. dirty checking + @Version 방식의 OptimisticLockException(500) 결함을 회피한 설계.

## 5. DEAD_LETTER 수동 재시도 (어드민)

`POST /api/v1/admin/notifications/{id}/retry`

- **`X-Admin-Id` 헤더 필수** — 누가 부활시켰는지 audit 추적
- DEAD_LETTER 상태에서만 허용 (다른 상태 → 409 Conflict)
- `attemptCount`는 0으로 초기화, `lastError`는 보존
- `restoredBy`/`restoredAt` 갱신, `restoreCount++`

```bash
curl -i -X POST 'http://localhost:8080/api/v1/admin/notifications/3/retry' \
  -H 'X-Admin-Id: 9001'
```

### 정상

```http
HTTP/1.1 200 OK

{
  "id": 3,
  "status": "PENDING",
  "attemptCount": 0,
  "restoredBy": 9001,
  "restoredAt": "2026-05-01T11:30:00",
  "restoreCount": 1,
  "lastError": "permanent error",
  ...
}
```

### X-Admin-Id 누락

```http
HTTP/1.1 400 Bad Request
{ "code": "MISSING_HEADER", "message": "missing required header: X-Admin-Id", ... }
```

### 잘못된 상태 (PENDING/SENT 등에 호출)

```http
HTTP/1.1 409 Conflict
{ "code": "INVALID_STATE", "message": "notification not in retryable state", ... }
```

> 메시지에 현재 상태(PENDING/SENT 등)를 노출하지 않는다. 다른 사용자의 알림 ID 추측 시 상태 정보가 oracle 이 되는 것을 막기 위함. 도메인 메서드 `Notification.resetForManualRetry` 는 디버깅용으로 상태를 포함한 메시지(`"manual retry allowed only from DEAD_LETTER, was X"`) 를 던지지만 production path 에서는 호출되지 않는다.

## 에러 응답 공통 포맷

```json
{
  "timestamp": "2026-05-01T10:30:00",
  "status": 400,
  "code": "VALIDATION_FAILED",
  "message": "...",
  "fieldErrors": [ { "field": "...", "message": "..." } ]
}
```

| HTTP | code | 발생 |
|---|---|---|
| 400 | VALIDATION_FAILED | DTO 검증 실패 (`@Valid`, `@NotNull`, `@Size` 등) |
| 400 | MISSING_HEADER | 필수 헤더 누락 (`X-User-Id`, `X-Admin-Id`) |
| 400 | TYPE_MISMATCH | path/query/header 파라미터 타입 불일치 |
| 400 | MALFORMED_BODY | JSON 파싱 실패 |
| 400 | ILLEGAL_ARGUMENT | 도메인 인자 검증 실패 |
| 404 | NOTIFICATION_NOT_FOUND | 존재하지 않거나 본인 알림이 아님 |
| 409 | INVALID_STATE | 도메인 상태 전이 위반 (예: PENDING에 수동 재시도) |
| 500 | INTERNAL_ERROR | 예기치 못한 오류 (라이브러리 IllegalState 등) |
