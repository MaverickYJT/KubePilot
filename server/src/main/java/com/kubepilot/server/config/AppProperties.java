package com.kubepilot.server.config;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public class AppProperties {
    private final Environment environment;

    public AppProperties(Environment environment) {
        this.environment = environment;
    }

    private String get(String key, String fallback) {
        String value = environment.getProperty(key);
        return value == null || value.isEmpty() ? fallback : value;
    }

    private Duration seconds(String key, double fallback) {
        String raw = environment.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return Duration.ofMillis((long) (fallback * 1000));
        }
        try {
            return Duration.ofMillis((long) (Double.parseDouble(raw.trim()) * 1000));
        } catch (NumberFormatException ex) {
            return Duration.ofMillis((long) (fallback * 1000));
        }
    }

    public String getWorkloadNamespace() {
        return get("WORKLOAD_NAMESPACE", "kubepilot");
    }

    public String getDevOperator() {
        return get("DEV_OPERATOR", "local-dev");
    }

    public List<String> getCorsOrigins() {
        return Arrays.stream(get("CORS_ORIGINS", "http://localhost:5173").split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    public String getPrometheusBaseUrl() {
        return get("PROMETHEUS_BASE_URL", "http://prometheus-operated.monitoring.svc:9090");
    }

    public Duration getPrometheusConnectTimeout() {
        return seconds("PROMETHEUS_CONNECT_TIMEOUT", 2.0);
    }

    public Duration getPrometheusReadTimeout() {
        return seconds("PROMETHEUS_READ_TIMEOUT", 8.0);
    }

    public String getCollectorBaseUrl() {
        return get("COLLECTOR_BASE_URL", "http://127.0.0.1:8001");
    }

    public Duration getCollectorConnectTimeout() {
        return seconds("COLLECTOR_CONNECT_TIMEOUT", 5.0);
    }

    public Duration getCollectorReadTimeout() {
        return seconds("COLLECTOR_READ_TIMEOUT", 30.0);
    }
}
