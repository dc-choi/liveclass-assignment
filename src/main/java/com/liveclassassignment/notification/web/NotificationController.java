package com.liveclassassignment.notification.web;

import com.liveclassassignment.common.web.PagedResponse;
import com.liveclassassignment.notification.application.NotificationCommandService;
import com.liveclassassignment.notification.application.NotificationQueryService;
import com.liveclassassignment.notification.application.RegistrationResult;
import com.liveclassassignment.notification.application.dto.NotificationResponse;
import com.liveclassassignment.notification.application.dto.RegisterNotificationRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/notifications")
@RequiredArgsConstructor
@Validated
public class NotificationController {

    private final NotificationCommandService commandService;
    private final NotificationQueryService queryService;

    @PutMapping("/{dedupKey}")
    public ResponseEntity<NotificationResponse> upsert(
        @PathVariable String dedupKey,
        @RequestHeader("X-User-Id") Long callerId,
        @Valid @RequestBody RegisterNotificationRequest request
    ) {
        RegistrationResult result = commandService.register(dedupKey, callerId, request);
        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(NotificationResponse.from(result.notification()));
    }

    @GetMapping("/{id}")
    public NotificationResponse getOne(
        @PathVariable Long id,
        @RequestHeader("X-User-Id") Long callerId
    ) {
        return queryService.getOwnedById(id, callerId);
    }

    @GetMapping
    public PagedResponse<NotificationResponse> list(
        @RequestHeader("X-User-Id") Long callerId,
        @RequestParam(required = false) Boolean read,
        @RequestParam(defaultValue = "0") @Min(0) int page,
        @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size
    ) {
        // createdAt 동일 시 비결정적 순서 → 페이지 간 누락/중복 가능성. id 를 secondary
        // key 로 추가해 안정 정렬 보장 (일괄 등록 시나리오에서도 정확).
        Pageable pageable = PageRequest.of(page, size,
            Sort.by(Sort.Direction.DESC, "createdAt", "id"));
        return PagedResponse.from(queryService.listForRecipient(callerId, read, pageable));
    }

    @PatchMapping("/{id}/read")
    public NotificationResponse markRead(
        @PathVariable Long id,
        @RequestHeader("X-User-Id") Long callerId
    ) {
        return commandService.markAsRead(id, callerId);
    }
}
