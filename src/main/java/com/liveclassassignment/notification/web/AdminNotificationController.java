package com.liveclassassignment.notification.web;

import com.liveclassassignment.notification.application.NotificationCommandService;
import com.liveclassassignment.notification.application.dto.NotificationResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/notifications")
@RequiredArgsConstructor
@Validated
public class AdminNotificationController {

    private final NotificationCommandService commandService;

    /**
     * DEAD_LETTER 알림 수동 재시도.
     * X-Admin-Id 헤더 필수 — 누가 부활시켰는지 audit 추적용. 헤더 검증/RBAC 은
     * 본 과제 범위 외이며, 실제 운영에서는 별도 어드민 인증 레이어(게이트웨이/
     * 네트워크 격리/M2M 토큰)가 필요. 여기서는 호출자 ID 보존만 강제한다.
     */
    @PostMapping("/{id}/retry")
    public NotificationResponse retry(
        @PathVariable Long id,
        @RequestHeader("X-Admin-Id") Long adminId
    ) {
        return commandService.manualRetry(id, adminId);
    }
}
