package com.kubepilot.server.error;

public class KubernetesUnavailableException extends RuntimeException {
    public KubernetesUnavailableException() {
        super("Kubernetes client could not be initialized");
    }

    public KubernetesUnavailableException(Throwable cause) {
        super("Kubernetes client could not be initialized", cause);
    }
}
