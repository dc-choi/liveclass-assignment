package com.liveclassassignment.notification.application;

import com.liveclassassignment.notification.application.dto.NotificationResponse;
import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationNotFoundException;
import com.liveclassassignment.notification.domain.NotificationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class NotificationQueryService {

    private final NotificationRepository repository;

    @Transactional(readOnly = true)
    public NotificationResponse getOwnedById(Long id, Long callerId) {
        Notification n = repository.findById(id)
            .orElseThrow(() -> new NotificationNotFoundException(id));
        n.assertOwnedBy(callerId);
        return NotificationResponse.from(n);
    }

    @Transactional(readOnly = true)
    public Page<NotificationResponse> listForRecipient(Long callerId, Boolean read, Pageable pageable) {
        Page<Notification> page;
        if (read == null) {
            page = repository.findByRecipientId(callerId, pageable);
        } else if (read) {
            page = repository.findByRecipientIdAndReadAtIsNotNull(callerId, pageable);
        } else {
            page = repository.findByRecipientIdAndReadAtIsNull(callerId, pageable);
        }
        return page.map(NotificationResponse::from);
    }
}
