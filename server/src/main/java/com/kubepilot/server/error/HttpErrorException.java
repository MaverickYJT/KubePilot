package com.kubepilot.server.error;

public class HttpErrorException extends ApiException {
    public HttpErrorException(int status, String message) {
        super(status, "http_error", message);
    }
}
