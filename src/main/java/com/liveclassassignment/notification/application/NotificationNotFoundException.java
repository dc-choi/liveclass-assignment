package com.liveclassassignment.notification.application;

public class NotificationNotFoundException extends RuntimeException {

    public NotificationNotFoundException(Long id) {
        super("notification not found: id=" + id);
    }
}
