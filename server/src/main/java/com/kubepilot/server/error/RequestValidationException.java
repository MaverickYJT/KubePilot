package com.kubepilot.server.error;

public class RequestValidationException extends RuntimeException {
    public RequestValidationException() {
        super("Invalid request parameters");
    }

    public RequestValidationException(String message) {
        super(message);
    }
}
