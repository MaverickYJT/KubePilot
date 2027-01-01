package com.kubepilot.server.f3;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;

import com.kubepilot.server.observability.FeatureJson;
import com.kubepilot.server.observability.WebhookSender;

public class EventAlertNotifier {
    public static final String LOCAL_TARGET_URL = "local://event-alert-center";
    private static final String GENERATOR_URL = "http://kubepilot.local/events/alerts";

    private final JdbcTemplate jdbc;
    private final WebhookSender webhookSender;

    public EventAlertNotifier(JdbcTemplate jdbc, WebhookSender webhookSender) {
        this.jdbc = jdbc;
        this.webhookSender = webhookSender;
    }

    public boolean deliver(Map<String, Object> alert, Map<String, Object> rule, long nowMs) {
        long alertId = FeatureJson.longValue(alert.get("id"), 0L);
        int attempt = FeatureJson.integer(alert.get("notification_attempts"), 0) + 1;
        String targetType = FeatureJson.string(rule.get("target_type"), "local").toLowerCase(java.util.Locale.ROOT);
        String targetUrl = FeatureJson.string(rule.get("target_url"), "");
        Map<String, String> headers = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : EventAlertRules.headersOf(rule).entrySet()) {
            if (e.getValue() != null) {
                headers.put(e.getKey(), String.valueOf(e.getValue()));
            }
        }

        if (targetType.equals("local")) {
            jdbc.update("UPDATE k8s_event_alerts SET notification_status = 'LOCAL', notification_attempts = ?, "
                            + "last_notify_at_ms = ?, next_retry_at_ms = NULL, notify_error = '', updated_at_ms = ? WHERE id = ?",
                    attempt, nowMs, nowMs, alertId);
            insertDelivery(alertId, attempt, LOCAL_TARGET_URL, 200, true, "", 0L, nowMs);
            return true;
        }

        Object payload = "alertmanager".equals(targetType)
                ? buildAlertmanagerPayload(alert) : buildWebhookPayload(alert);
        String effectiveUrl = targetUrl;
        if ("alertmanager".equals(targetType)) {
            String trimmed = targetUrl.trim();
            while (trimmed.endsWith("/")) {
                trimmed = trimmed.substring(0, trimmed.length() - 1);
            }
            effectiveUrl = trimmed.endsWith("/api/v2/alerts") ? trimmed : trimmed + "/api/v2/alerts";
        }

        WebhookSender.DeliveryResult result;
        try {
            result = webhookSender.post(effectiveUrl, headers, payload, Duration.ofSeconds(10));
        } catch (Exception ex) {
            result = new WebhookSender.DeliveryResult(false, 0, 0, "",
                    ex.getClass().getSimpleName() + ": " + ex.getMessage());
        }
        if (result == null) {
            result = new WebhookSender.DeliveryResult(false, 0, 0, "", "empty delivery result");
        }

        String displayTarget = WebhookSender.displayUrl(effectiveUrl);
        if (result.ok()) {
            jdbc.update("UPDATE k8s_event_alerts SET notification_status = 'SENT', notification_attempts = ?, "
                            + "last_notify_at_ms = ?, next_retry_at_ms = NULL, notify_error = '', updated_at_ms = ? WHERE id = ?",
                    attempt, nowMs, nowMs, alertId);
            insertDelivery(alertId, attempt, displayTarget, result.statusCode(), true, "", result.durationMs(), nowMs);
            return true;
        }

        long backoffSeconds = Math.min(300L, (1L << Math.min(attempt, 10)) * 5L);
        long nextRetry = nowMs + backoffSeconds * 1000L;
        String error = result.error() != null && !result.error().isBlank()
                ? result.error() : "HTTP " + result.statusCode();
        jdbc.update("UPDATE k8s_event_alerts SET notification_status = 'FAILED', notification_attempts = ?, "
                        + "last_notify_at_ms = ?, next_retry_at_ms = ?, notify_error = ?, updated_at_ms = ? WHERE id = ?",
                attempt, nowMs, nextRetry, EventSupport.truncate(error, 2000), nowMs, alertId);
        insertDelivery(alertId, attempt, displayTarget, result.statusCode(), false, error, result.durationMs(), nowMs);
        return false;
    }

    public void markSuppressed(long alertId, long nowMs) {
        jdbc.update("UPDATE k8s_event_alerts SET notification_status = 'SUPPRESSED', next_retry_at_ms = NULL, updated_at_ms = ? WHERE id = ?",
                nowMs, alertId);
    }

    private void insertDelivery(long alertId, int attempt, String targetUrl, int statusCode, boolean ok,
                                String errorMessage, long durationMs, long nowMs) {
        jdbc.update("INSERT INTO k8s_event_alert_deliveries "
                        + "(alert_id, attempt, target_url, status_code, ok, error_message, duration_ms, created_at_ms) "
                        + "VALUES (?,?,?,?,?,?,?,?)",
                alertId, attempt, EventSupport.truncate(targetUrl, 1024), statusCode, ok,
                EventSupport.truncate(errorMessage, 2000), durationMs, nowMs);
    }

    private Object buildAlertmanagerPayload(Map<String, Object> alert) {
        Map<String, String> labels = new LinkedHashMap<>();
        Map<String, Object> rawLabels = alert.get("labels") instanceof Map<?, ?>
                ? FeatureJson.asMap(alert.get("labels")) : FeatureJson.map(FeatureJson.string(alert.get("labels_json"), "{}"));
        rawLabels.forEach((k, v) -> labels.put(k, v == null ? "" : String.valueOf(v)));
        labels.putIfAbsent("alertname", FeatureJson.string(alert.get("rule_key"), "k8s-event"));
        labels.putIfAbsent("severity", FeatureJson.string(alert.get("severity"), "warning"));

        Map<String, Object> rawAnnotations = alert.get("annotations") instanceof Map<?, ?>
                ? FeatureJson.asMap(alert.get("annotations")) : FeatureJson.map(FeatureJson.string(alert.get("annotations_json"), "{}"));
        Map<String, String> annotations = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : rawAnnotations.entrySet()) {
            if (entry.getValue() == null || entry.getValue() instanceof String || entry.getValue() instanceof Number
                    || entry.getValue() instanceof Boolean) {
                annotations.put(entry.getKey(), entry.getValue() == null ? "" : String.valueOf(entry.getValue()));
            }
        }

        List<Map<String, Object>> list = new ArrayList<>();
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("labels", labels);
        item.put("annotations", annotations);
        item.put("startsAt", FeatureJson.iso(EventSupport.asLong(alert.get("firing_at_ms"))));
        if ("RECOVERED".equalsIgnoreCase(FeatureJson.string(alert.get("status"), "FIRING"))) {
            Long resolved = EventSupport.asLong(alert.get("resolved_at_ms"));
            item.put("endsAt", FeatureJson.iso(resolved != null ? resolved : System.currentTimeMillis()));
        }
        item.put("generatorURL", GENERATOR_URL);
        list.add(item);
        return list;
    }

    private Map<String, Object> buildWebhookPayload(Map<String, Object> alert) {
        Map<String, Object> labels = alert.get("labels") instanceof Map<?, ?>
                ? FeatureJson.asMap(alert.get("labels")) : FeatureJson.map(FeatureJson.string(alert.get("labels_json"), "{}"));
        Map<String, Object> annotations = alert.get("annotations") instanceof Map<?, ?>
                ? FeatureJson.asMap(alert.get("annotations")) : FeatureJson.map(FeatureJson.string(alert.get("annotations_json"), "{}"));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("alert_id", FeatureJson.longValue(alert.get("id"), 0L));
        payload.put("rule_key", FeatureJson.string(alert.get("rule_key"), ""));
        payload.put("status", FeatureJson.string(alert.get("status"), "FIRING"));
        payload.put("severity", FeatureJson.string(alert.get("severity"), "warning"));
        payload.put("labels", labels);
        payload.put("annotations", annotations);
        payload.put("starts_at", FeatureJson.iso(EventSupport.asLong(alert.get("firing_at_ms"))));
        payload.put("resolved_at", FeatureJson.iso(EventSupport.asLong(alert.get("resolved_at_ms"))));
        payload.put("event_summary", FeatureJson.string(annotations.get("summary"), ""));
        return payload;
    }
}
