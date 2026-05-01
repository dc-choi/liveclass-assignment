package com.liveclassassignment.notification.infrastructure.sender;

public class SenderFailureException extends RuntimeException {

    public SenderFailureException(String message) {
        super(message);
    }

    public SenderFailureException(String message, Throwable cause) {
        super(message, cause);
    }
}
