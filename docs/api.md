# API 명세 및 샘플

모든 요청에는 `X-User-Id` 헤더(호출자 ID)가 필요하다 (`/api/v1/admin/...` 제외 — 본 과제에서는 어드민 인증 미구현).

## 1. 알림 등록 (멱등)

`PUT /api/v1/notifications/{dedupKey}`

`dedupKey`는 클라이언트가 결정. 권장 형식 `{type}:{recipientId}:{eventId}`.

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
  "type": "ENROLLMENT_COMPLETED",
  "channel": "EMAIL",
  "referenceType": "ENROLLMENT",
  "referenceId": 999,
  "status": "PENDING",
  "attemptCount": 0,
  "maxAttempts": 5,
  "nextAttemptAt": "2026-05-01T10:30:00",
  "scheduledAt": null,
  "sentAt": null,
  "readAt": null,
  "lastError": null,
  "createdAt": "2026-05-01T10:30:00",
  "updatedAt": "2026-05-01T10:30:00"
}
```

### 응답 (동일 키 재호출)

```http
HTTP/1.1 200 OK
```

본문은 첫 응답과 동일 (id 동일). 본문 변경 시도는 무시되고 기존 리소스가 그대로 반환된다 (알림은 한번 등록되면 불변).

### 검증 실패 (필수 필드 누락)

```http
HTTP/1.1 400 Bad Request

{
  "timestamp": "2026-05-01T10:30:00",
  "status": 400,
  "code": "VALIDATION_FAILED",
  "message": "request validation failed",
  "fieldErrors": [
    { "field": "type", "message": "must not be null" },
    { "field": "channel", "message": "must not be null" }
  ]
}
```

### 헤더 누락

```http
HTTP/1.1 400 Bad Request

{ "code": "MISSING_HEADER", "message": "missing required header: X-User-Id", ... }
```

## 2. 알림 단건 조회

`GET /api/v1/notifications/{id}`

호출자(`X-User-Id`) ≠ 알림 수신자면 404 — 소유자가 아니면 알림 존재 자체를 숨긴다.

### 요청

```bash
curl -i 'http://localhost:8080/api/v1/notifications/1' \
  -H 'X-User-Id: 42'
```

### 응답

```http
HTTP/1.1 200 OK

{
  "id": 1,
  "dedupKey": "enrollment-completed:42:e-1",
  "recipientId": 42,
  "type": "ENROLLMENT_COMPLETED",
  "channel": "EMAIL",
  "status": "SENT",
  "sentAt": "2026-05-01T10:30:02",
  ...
}
```

### 다른 사용자 시도

```http
HTTP/1.1 404 Not Found

{ "code": "NOTIFICATION_NOT_FOUND", "message": "notification not found: id=1", ... }
```

## 3. 사용자 알림 목록

`GET /api/v1/notifications?read={bool}&page={n}&size={n}`

- `read`: 생략 시 모두, `true`/`false`로 읽음/안읽음 필터
- `page`: 0-based, 기본 0
- `size`: 1~100, 기본 20
- 정렬: `createdAt DESC` (최신순)

### 요청

```bash
curl -s 'http://localhost:8080/api/v1/notifications?read=false&page=0&size=10' \
  -H 'X-User-Id: 42' | jq
```

### 응답

```json
{
  "items": [
    {
      "id": 5,
      "dedupKey": "class-d1:42:c-9",
      "recipientId": 42,
      "type": "CLASS_D1",
      "channel": "IN_APP",
      "status": "SENT",
      "readAt": null,
      "createdAt": "2026-05-01T10:35:00",
      ...
    },
    ...
  ],
  "page": 0,
  "size": 10,
  "totalElements": 7,
  "totalPages": 1,
  "hasNext": false
}
```

## 4. 읽음 처리 (멱등)

`PATCH /api/v1/notifications/{id}/read`

- 첫 호출 시 `readAt` 기록
- 이후 호출은 200 OK + 기존 `readAt` 유지 (여러 기기 동시 읽음 처리 안전)

```bash
curl -i -X PATCH 'http://localhost:8080/api/v1/notifications/5/read' \
  -H 'X-User-Id: 42'
```

```http
HTTP/1.1 200 OK
{ "id": 5, "readAt": "2026-05-01T11:00:00", ... }
```

## 5. DEAD_LETTER 수동 재시도 (어드민)

`POST /api/v1/admin/notifications/{id}/retry`

- DEAD_LETTER 상태에서만 허용 — 다른 상태에서는 409 Conflict
- `attemptCount` 0으로 초기화 (새 시도)
- `lastError`는 보존 (직전 사유 추적)

```bash
curl -i -X POST 'http://localhost:8080/api/v1/admin/notifications/3/retry'
```

### 정상

```http
HTTP/1.1 200 OK

{
  "id": 3,
  "status": "PENDING",
  "attemptCount": 0,
  "nextAttemptAt": "2026-05-01T11:30:00",
  "lastError": "permanent error",  // 보존
  ...
}
```

### 잘못된 상태

```http
HTTP/1.1 409 Conflict

{ "code": "INVALID_STATE", "message": "manual retry allowed only from DEAD_LETTER, was PENDING", ... }
```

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
| 400 | VALIDATION_FAILED | DTO 검증 실패 (`@Valid`, `@NotNull` 등) |
| 400 | MISSING_HEADER | 필수 헤더 누락 (`X-User-Id` 등) |
| 400 | TYPE_MISMATCH | path/query 파라미터 타입 불일치 |
| 400 | MALFORMED_BODY | JSON 파싱 실패 |
| 400 | ILLEGAL_ARGUMENT | 도메인 인자 검증 실패 |
| 404 | NOTIFICATION_NOT_FOUND | 존재하지 않거나 본인 알림이 아님 |
| 409 | INVALID_STATE | 도메인 상태 전이 위반 (예: PENDING에 수동 재시도) |
| 500 | INTERNAL_ERROR | 예기치 못한 오류 |
