package com.liveclassassignment.notification.application;

import com.liveclassassignment.notification.domain.Notification;

public record RegistrationResult(Notification notification, boolean created) {

    public static RegistrationResult created(Notification n) {
        return new RegistrationResult(n, true);
    }

    public static RegistrationResult alreadyExists(Notification n) {
        return new RegistrationResult(n, false);
    }
}
