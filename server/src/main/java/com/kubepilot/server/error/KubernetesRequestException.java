package com.kubepilot.server.error;

public class KubernetesRequestException extends RuntimeException {
    private final int statusCode;
    private final boolean outcomeUnknown;

    public KubernetesRequestException(int statusCode, boolean outcomeUnknown) {
        super("Kubernetes API request failed");
        this.statusCode = statusCode;
        this.outcomeUnknown = outcomeUnknown;
    }

    public int getStatusCode() {
        return statusCode;
    }

    public boolean isOutcomeUnknown() {
        return outcomeUnknown;
    }
}
