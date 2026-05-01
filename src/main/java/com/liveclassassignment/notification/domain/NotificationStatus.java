package com.liveclassassignment.notification.domain;

public enum NotificationStatus {
    PENDING,
    PROCESSING,
    SENT,
    DEAD_LETTER;

    public boolean isTerminal() {
        return this == SENT || this == DEAD_LETTER;
    }
}
