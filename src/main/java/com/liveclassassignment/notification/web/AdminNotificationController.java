package com.liveclassassignment.notification.web;

import com.liveclassassignment.notification.application.NotificationCommandService;
import com.liveclassassignment.notification.application.dto.NotificationResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/notifications")
@RequiredArgsConstructor
public class AdminNotificationController {

    private final NotificationCommandService commandService;

    /**
     * DEAD_LETTER 알림 수동 재시도.
     * 운영자가 외부 원인 해결 후 명시적으로 호출. 인증/권한은 본 과제 범위 외이며,
     * 실제 운영에서는 별도 어드민 인증 레이어 (예: 별도 게이트웨이 + RBAC) 가 필요.
     */
    @PostMapping("/{id}/retry")
    public NotificationResponse retry(@PathVariable Long id) {
        return commandService.manualRetry(id);
    }
}
