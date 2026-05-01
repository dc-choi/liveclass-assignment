package com.liveclassassignment.notification.web;

import com.liveclassassignment.notification.application.NotificationCommandService;
import com.liveclassassignment.notification.application.RegistrationResult;
import com.liveclassassignment.notification.application.dto.NotificationResponse;
import com.liveclassassignment.notification.application.dto.RegisterNotificationRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/notifications")
@RequiredArgsConstructor
public class NotificationController {

    private final NotificationCommandService commandService;

    @PutMapping("/{dedupKey}")
    public ResponseEntity<NotificationResponse> upsert(
        @PathVariable String dedupKey,
        @RequestHeader("X-User-Id") Long callerId,
        @Valid @RequestBody RegisterNotificationRequest request
    ) {
        RegistrationResult result = commandService.register(dedupKey, request);
        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(NotificationResponse.from(result.notification()));
    }
}
