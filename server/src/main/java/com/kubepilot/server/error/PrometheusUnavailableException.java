package com.kubepilot.server.error;

public class PrometheusUnavailableException extends RuntimeException {
    public PrometheusUnavailableException() {
        super("Monitoring data source is unavailable");
    }

    public PrometheusUnavailableException(Throwable cause) {
        super("Monitoring data source is unavailable", cause);
    }
}
