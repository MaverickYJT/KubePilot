package com.kubepilot.server.f3;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.observability.FeatureAudit;
import com.kubepilot.server.observability.FeatureJson;
import com.kubepilot.server.observability.ObservabilityProperties;
import com.kubepilot.server.observability.WebhookSender;

@Service
public class EventAlertService {
    private static final Logger log = LoggerFactory.getLogger(EventAlertService.class);
    private static final String RULE_TYPE = "k8s_event_alert_rule";
    private static final String ALERT_TYPE = "k8s_event_alert";

    private final JdbcTemplate jdbc;
    private final ObservabilityProperties properties;
    private final FeatureAudit audit;
    private final WebhookSender webhookSender;
    private final EventAlertNotifier notifier;
    private final EventAlertEngine engine;
    private final AtomicBoolean evaluating = new AtomicBoolean(false);

    public EventAlertService(JdbcTemplate jdbc, ObservabilityProperties properties,
                             FeatureAudit audit, WebhookSender webhookSender) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.audit = audit;
        this.webhookSender = webhookSender;
        this.notifier = new EventAlertNotifier(jdbc, webhookSender);
        this.engine = new EventAlertEngine(jdbc, notifier);
    }

    public Map<String, Object> createRule(Map<String, Object> body) {
        Map<String, Object> normalized = EventAlertRules.normalizeRuleInput(body, null, webhookSender);
        String ruleKey = String.valueOf(normalized.get("rule_key"));
        Integer existing = jdbc.queryForObject("SELECT COUNT(*) FROM k8s_event_alert_rules WHERE rule_key = ?", Integer.class, ruleKey);
        if (existing != null && existing > 0) {
            throw FeatureException.conflict("rule_key already exists: " + ruleKey);
        }
        long now = System.currentTimeMillis();
        try {
            jdbc.update("INSERT INTO k8s_event_alert_rules (rule_key, name, mode, severity, enabled, builtin, "
                            + "conditions_json, dedupe_window_seconds, target_type, target_url, target_headers_json, "
                            + "created_by, created_at_ms, updated_at_ms) VALUES (?,?,?,?,?,FALSE,?,?,?,?,?,'local-dev',?,?)",
                    ruleKey, normalized.get("name"), normalized.get("mode"), normalized.get("severity"),
                    normalized.get("enabled"), FeatureJson.json(normalized.get("conditions")),
                    normalized.get("dedupe_window_seconds"), normalized.get("target_type"), normalized.get("target_url"),
                    FeatureJson.json(normalized.get("target_headers")), now, now);
        } catch (DuplicateKeyException ex) {
            throw FeatureException.conflict("rule_key already exists: " + ruleKey);
        }
        Map<String, Object> row = EventSupport.rowOrNull(jdbc, "SELECT * FROM k8s_event_alert_rules WHERE rule_key = ?", ruleKey);
        Map<String, Object> result = EventAlertRules.ruleToJson(row);
        audit.success("CREATE", RULE_TYPE, ruleKey, null, body, Map.of("id", result.get("id"), "rule_key", ruleKey));
        return result;
    }

    public Map<String, Object> updateRule(long id, Map<String, Object> body) {
        Map<String, Object> existing = requireRuleRow(id);
        Map<String, Object> normalized = EventAlertRules.normalizeRuleInput(body, existing, webhookSender);
        String ruleKey = String.valueOf(normalized.get("rule_key"));
        Integer conflicts = jdbc.queryForObject("SELECT COUNT(*) FROM k8s_event_alert_rules WHERE rule_key = ? AND id <> ?",
                Integer.class, ruleKey, id);
        if (conflicts != null && conflicts > 0) {
            throw FeatureException.conflict("rule_key already exists: " + ruleKey);
        }
        long now = System.currentTimeMillis();
        jdbc.update("UPDATE k8s_event_alert_rules SET rule_key = ?, name = ?, mode = ?, severity = ?, enabled = ?, "
                        + "conditions_json = ?, dedupe_window_seconds = ?, target_type = ?, target_url = ?, target_headers_json = ?, updated_at_ms = ? WHERE id = ?",
                ruleKey, normalized.get("name"), normalized.get("mode"), normalized.get("severity"),
                normalized.get("enabled"), FeatureJson.json(normalized.get("conditions")),
                normalized.get("dedupe_window_seconds"), normalized.get("target_type"), normalized.get("target_url"),
                FeatureJson.json(normalized.get("target_headers")), now, id);
        Map<String, Object> fresh = requireRuleRow(id);
        audit.success("UPDATE", RULE_TYPE, ruleKey, null, body, Map.of("id", id));
        return EventAlertRules.ruleToJson(fresh);
    }

    public Map<String, Object> enableRule(long id, Map<String, Object> body) {
        Map<String, Object> existing = requireRuleRow(id);
        boolean enabled = body == null ? true : FeatureJson.bool(body.get("enabled"), true);
        jdbc.update("UPDATE k8s_event_alert_rules SET enabled = ?, updated_at_ms = ? WHERE id = ?",
                enabled, System.currentTimeMillis(), id);
        audit.success("UPDATE", RULE_TYPE, String.valueOf(existing.get("rule_key")), null,
                Map.of("enabled", enabled), Map.of("id", id, "enabled", enabled));
        return EventAlertRules.ruleToJson(requireRuleRow(id));
    }

    public Map<String, Object> silenceRule(long id, Map<String, Object> body) {
        Map<String, Object> existing = requireRuleRow(id);
        if (body == null || body.get("duration_seconds") == null) {
            throw FeatureException.badRequest("duration_seconds is required");
        }
        int duration = FeatureJson.integer(body.get("duration_seconds"), -1);
        if (duration < 0 || duration > 86_400) {
            throw FeatureException.badRequest("duration_seconds must be between 0 and 86400");
        }
        long now = System.currentTimeMillis();
        Long silenceUntil = duration == 0 ? null : now + duration * 1000L;
        jdbc.update("UPDATE k8s_event_alert_rules SET silence_until_ms = ?, updated_at_ms = ? WHERE id = ?",
                silenceUntil, now, id);
        if (duration > 0) {
            jdbc.update("UPDATE k8s_event_alerts SET notification_status = 'SUPPRESSED', next_retry_at_ms = NULL, updated_at_ms = ? "
                    + "WHERE rule_id = ? AND status = 'FIRING'", now, id);
        } else {
            jdbc.update("UPDATE k8s_event_alerts SET notification_status = 'PENDING', updated_at_ms = ? "
                    + "WHERE rule_id = ? AND status = 'FIRING' AND notification_status = 'SUPPRESSED'", now, id);
        }
        String action = duration == 0 ? "UNSILENCE" : "SILENCE";
        audit.success(action, RULE_TYPE, String.valueOf(existing.get("rule_key")), null, body, Map.of("silence_until_ms", silenceUntil == null ? 0L : silenceUntil));
        return EventAlertRules.ruleToJson(requireRuleRow(id));
    }

    public Map<String, Object> deleteRule(long id) {
        Map<String, Object> existing = requireRuleRow(id);
        long now = System.currentTimeMillis();
        jdbc.update("UPDATE k8s_event_alerts SET status = 'RECOVERED', resolved_at_ms = ?, updated_at_ms = ? WHERE rule_id = ? AND status = 'FIRING'",
                now, now, id);
        jdbc.update("DELETE FROM k8s_event_alert_states WHERE rule_id = ?", id);
        jdbc.update("DELETE FROM k8s_event_alert_rules WHERE id = ?", id);
        String ruleKey = String.valueOf(existing.get("rule_key"));
        audit.success("DELETE", RULE_TYPE, ruleKey, null, Map.of("id", id), Map.of("deleted", true));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("rule_key", ruleKey);
        result.put("deleted", true);
        return result;
    }

    public Map<String, Object> getRule(long id) {
        return EventAlertRules.ruleToJson(requireRuleRow(id));
    }

    public Map<String, Object> listRules(Map<String, String> query) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        String enabled = query.get("enabled");
        if (enabled != null && !enabled.isBlank()) {
            where.append(" AND enabled = ?");
            args.add(Boolean.parseBoolean(enabled));
        }
        String severity = query.get("severity");
        if (severity != null && !severity.isBlank()) {
            where.append(" AND LOWER(severity) = LOWER(?)");
            args.add(severity);
        }
        String keyword = query.get("keyword");
        if (keyword != null && !keyword.isBlank()) {
            String like = "%" + keyword.toLowerCase(Locale.ROOT) + "%";
            where.append(" AND (LOWER(name) LIKE ? OR LOWER(rule_key) LIKE ?)");
            args.add(like);
            args.add(like);
        }
        List<Map<String, Object>> rows = EventSupport.rows(jdbc,
                "SELECT * FROM k8s_event_alert_rules" + where + " ORDER BY id ASC", args.toArray());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            items.add(EventAlertRules.ruleToJson(row));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("total", items.size());
        return result;
    }

    public Map<String, Object> testRule(Map<String, Object> body) {
        Map<String, Object> input = body == null ? Map.of() : body;
        Map<String, Object> normalized = null;
        String error = null;
        try {
            Map<String, Object> merged = new LinkedHashMap<>();
            if (input.get("rule_id") != null) {
                long ruleId = FeatureJson.longValue(input.get("rule_id"), 0L);
                Map<String, Object> existing = requireRuleRow(ruleId);
                merged.putAll(EventAlertRules.ruleToJson(existing));
            }
            if (input.get("rule") != null) {
                merged.putAll(FeatureJson.asMap(input.get("rule")));
            }
            if (FeatureJson.string(merged.get("rule_key"), "").isBlank()) {
                merged.put("rule_key", "rule-test");
            }
            if (FeatureJson.string(merged.get("name"), "").isBlank()) {
                merged.put("name", merged.get("rule_key"));
            }
            normalized = EventAlertRules.normalizeRuleInput(merged, null, webhookSender);
        } catch (FeatureException ex) {
            error = ex.getMessage();
        }

        Map<String, Object> result = new LinkedHashMap<>();
        if (error != null || normalized == null) {
            result.put("valid", false);
            result.put("error", error);
            result.put("matched_count", 0);
            result.put("would_fire", false);
            result.put("groups", List.of());
            result.put("target_preview", Map.of("type", "local", "url", "", "headers", Map.of()));
            return result;
        }

        Map<String, Object> conditions = FeatureJson.asMap(normalized.get("conditions"));
        String ruleKey = String.valueOf(normalized.get("rule_key"));
        String severity = String.valueOf(normalized.get("severity"));
        String mode = String.valueOf(normalized.get("mode"));
        int fireLimit = mode.equals("COUNT")
                ? FeatureJson.integer(conditions.get("threshold"), 5)
                : FeatureJson.integer(conditions.get("min_count"), 1);
        List<String> groupBy = EventSupport.toStringList(conditions.get("group_by"));
        Pattern reasonPattern = EventSupport.compileRegex(FeatureJson.string(conditions.get("reason_regex"), ""), "reason_regex");
        Pattern messagePattern = EventSupport.compileRegex(FeatureJson.string(conditions.get("message_regex"), ""), "message_regex");

        List<Map<String, Object>> groups = new ArrayList<>();
        int matchedCount = 0;
        boolean wouldFire = false;
        if (input.get("sample_event") instanceof Map<?, ?>) {
            Map<String, Object> sample = FeatureJson.asMap(input.get("sample_event"));
            boolean matched = EventAlertRules.matchesConditions(sample, conditions, reasonPattern, messagePattern);
            if (matched) {
                matchedCount = 1;
                Map<String, Object> labels = EventAlertRules.groupLabels(sample, groupBy, FeatureJson.asMap(conditions.get("labels")), severity, ruleKey);
                Map<String, Object> group = new LinkedHashMap<>();
                group.put("group_key", EventAlertRules.groupKeyOf(labels, groupBy));
                group.put("labels", labels);
                group.put("match_count", 1);
                group.put("sample_event", sample);
                groups.add(group);
                wouldFire = fireLimit <= 1;
            }
        } else {
            long now = System.currentTimeMillis();
            int windowSeconds = FeatureJson.integer(conditions.get("window_seconds"), 300);
            List<Map<String, Object>> candidates = EventSupport.rows(jdbc,
                    "SELECT * FROM k8s_events WHERE COALESCE(last_time_ms, ingest_time_ms) >= ? AND COALESCE(last_time_ms, ingest_time_ms) <= ? "
                            + "ORDER BY last_time_ms DESC, id DESC LIMIT 20000", now - windowSeconds * 1000L, now + 300_000L);
            Map<String, List<Map<String, Object>>> grouped = new LinkedHashMap<>();
            Map<String, Map<String, Object>> labelsByKey = new LinkedHashMap<>();
            for (Map<String, Object> row : candidates) {
                if (!EventAlertRules.matchesConditions(row, conditions, reasonPattern, messagePattern)) {
                    continue;
                }
                matchedCount++;
                Map<String, Object> labels = EventAlertRules.groupLabels(row, groupBy, FeatureJson.asMap(conditions.get("labels")), severity, ruleKey);
                String key = EventAlertRules.groupKeyOf(labels, groupBy);
                grouped.computeIfAbsent(key, k -> new ArrayList<>()).add(row);
                labelsByKey.putIfAbsent(key, labels);
            }
            for (Map.Entry<String, List<Map<String, Object>>> entry : grouped.entrySet()) {
                int count = entry.getValue().size();
                if (count >= fireLimit) {
                    wouldFire = true;
                }
                Map<String, Object> group = new LinkedHashMap<>();
                group.put("group_key", entry.getKey());
                group.put("labels", labelsByKey.get(entry.getKey()));
                group.put("match_count", count);
                group.put("sample_event", EventSupport.formatEvent(entry.getValue().get(0), false));
                groups.add(group);
            }
        }

        String targetType = String.valueOf(normalized.get("target_type"));
        Map<String, Object> targetPreview = new LinkedHashMap<>();
        targetPreview.put("type", targetType);
        targetPreview.put("url", targetType.equals("local") ? "" : normalized.get("target_url"));
        targetPreview.put("headers", EventSupport.redactHeaders(FeatureJson.asMap(normalized.get("target_headers"))));

        result.put("valid", true);
        result.put("matched_count", matchedCount);
        result.put("would_fire", wouldFire);
        result.put("groups", groups);
        result.put("target_preview", targetPreview);
        return result;
    }

    public Map<String, Object> listAlerts(Map<String, String> query) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        String status = query.get("status");
        if (status != null && !status.isBlank()) {
            where.append(" AND status = ?");
            args.add(status.toUpperCase(Locale.ROOT));
        }
        String severity = query.get("severity");
        if (severity != null && !severity.isBlank()) {
            where.append(" AND LOWER(severity) = LOWER(?)");
            args.add(severity);
        }
        String ruleKey = query.get("rule_key");
        if (ruleKey != null && !ruleKey.isBlank()) {
            where.append(" AND rule_key = ?");
            args.add(ruleKey);
        }
        String keyword = query.get("keyword");
        if (keyword != null && !keyword.isBlank()) {
            String like = "%" + keyword.toLowerCase(Locale.ROOT) + "%";
            where.append(" AND (LOWER(rule_key) LIKE ? OR LOWER(rule_name) LIKE ? OR LOWER(annotations_json) LIKE ? OR LOWER(labels_json) LIKE ?)");
            args.add(like);
            args.add(like);
            args.add(like);
            args.add(like);
        }
        String acknowledged = query.get("acknowledged");
        if (acknowledged != null && !acknowledged.isBlank()) {
            where.append(" AND acknowledged = ?");
            args.add(Boolean.parseBoolean(acknowledged));
        }
        Long start = EventSupport.parseTime(query.get("start"));
        Long end = EventSupport.parseTime(query.get("end"));
        if (start != null) {
            where.append(" AND firing_at_ms >= ?");
            args.add(start);
        }
        if (end != null) {
            where.append(" AND firing_at_ms <= ?");
            args.add(end);
        }
        Long totalObj = jdbc.queryForObject("SELECT COUNT(*) FROM k8s_event_alerts" + where, Long.class, args.toArray());
        long total = totalObj == null ? 0L : totalObj;
        int page = EventSupport.pageParam(query.get("page"), 1);
        int pageSize = EventSupport.pageSizeParam(query.get("page_size"), 20, 200);
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(pageSize);
        pageArgs.add((long) (page - 1) * pageSize);
        List<Map<String, Object>> rows = EventSupport.rows(jdbc,
                "SELECT * FROM k8s_event_alerts" + where + " ORDER BY firing_at_ms DESC, id DESC LIMIT ? OFFSET ?",
                pageArgs.toArray());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            items.add(alertToJson(row));
        }
        Map<String, Object> summaryRow = EventSupport.rowOrNull(jdbc,
                "SELECT COALESCE(SUM(CASE WHEN status = 'FIRING' THEN 1 ELSE 0 END), 0) AS firing, "
                        + "COALESCE(SUM(CASE WHEN status = 'RECOVERED' THEN 1 ELSE 0 END), 0) AS recovered, "
                        + "COALESCE(SUM(CASE WHEN status = 'FIRING' AND severity = 'critical' THEN 1 ELSE 0 END), 0) AS critical, "
                        + "COALESCE(SUM(CASE WHEN status = 'FIRING' AND severity = 'warning' THEN 1 ELSE 0 END), 0) AS warning, "
                        + "COALESCE(SUM(CASE WHEN acknowledged = FALSE THEN 1 ELSE 0 END), 0) AS unacked FROM k8s_event_alerts");
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("firing", summaryRow == null ? 0L : summaryRow.get("firing"));
        summary.put("recovered", summaryRow == null ? 0L : summaryRow.get("recovered"));
        summary.put("critical", summaryRow == null ? 0L : summaryRow.get("critical"));
        summary.put("warning", summaryRow == null ? 0L : summaryRow.get("warning"));
        summary.put("unacked", summaryRow == null ? 0L : summaryRow.get("unacked"));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("total", total);
        result.put("page", page);
        result.put("page_size", pageSize);
        result.put("summary", summary);
        return result;
    }

    public Map<String, Object> getAlert(long id) {
        Map<String, Object> row = requireAlertRow(id);
        Map<String, Object> result = alertToJson(row);
        List<Map<String, Object>> deliveryRows = EventSupport.rows(jdbc,
                "SELECT * FROM k8s_event_alert_deliveries WHERE alert_id = ? ORDER BY id DESC", id);
        List<Map<String, Object>> deliveries = new ArrayList<>();
        for (Map<String, Object> d : deliveryRows) {
            Map<String, Object> item = new LinkedHashMap<>(d);
            item.put("created_at", FeatureJson.iso(EventSupport.asLong(d.get("created_at_ms"))));
            deliveries.add(item);
        }
        Map<String, Object> labels = FeatureJson.map(FeatureJson.string(row.get("labels_json"), "{}"));
        StringBuilder evWhere = new StringBuilder(" WHERE 1=1");
        List<Object> evArgs = new ArrayList<>();
        for (String col : List.of("namespace", "type", "reason", "category", "involved_kind", "involved_name",
                "pod_name", "workload_kind", "workload_name", "node_name")) {
            Object val = labels.get(col);
            if (val != null && !String.valueOf(val).isBlank()) {
                evWhere.append(" AND ").append(col).append(" = ?");
                evArgs.add(String.valueOf(val));
            }
        }
        List<Map<String, Object>> evRows = EventSupport.rows(jdbc,
                "SELECT * FROM k8s_events" + evWhere + " ORDER BY last_time_ms DESC, id DESC LIMIT 10", evArgs.toArray());
        List<Map<String, Object>> recentEvents = new ArrayList<>();
        for (Map<String, Object> ev : evRows) {
            recentEvents.add(EventSupport.formatEvent(ev, false));
        }
        result.put("deliveries", deliveries);
        result.put("recent_events", recentEvents);
        return result;
    }

    public Map<String, Object> ackAlert(long id, Map<String, Object> body) {
        Map<String, Object> row = requireAlertRow(id);
        String operator = body == null ? "" : FeatureJson.string(body.get("operator"), "").trim();
        if (operator.isEmpty()) {
            operator = "local-dev";
        }
        long now = System.currentTimeMillis();
        jdbc.update("UPDATE k8s_event_alerts SET acknowledged = TRUE, acknowledged_by = ?, acknowledged_at_ms = ?, updated_at_ms = ? WHERE id = ?",
                operator, now, now, id);
        String namespace = FeatureJson.map(FeatureJson.string(row.get("labels_json"), "{}")).get("namespace") == null ? null
                : String.valueOf(FeatureJson.map(FeatureJson.string(row.get("labels_json"), "{}")).get("namespace"));
        audit.success("ACK", ALERT_TYPE, String.valueOf(id), namespace, Map.of("operator", operator), Map.of("acknowledged", true));
        return alertToJson(requireAlertRow(id));
    }

    public Map<String, Object> resolveAlert(long id) {
        Map<String, Object> row = requireAlertRow(id);
        long now = System.currentTimeMillis();
        jdbc.update("UPDATE k8s_event_alerts SET status = 'RECOVERED', resolved_at_ms = ?, last_evaluated_at_ms = ?, updated_at_ms = ? WHERE id = ?",
                now, now, now, id);
        jdbc.update("UPDATE k8s_event_alert_states SET active_alert_id = NULL, updated_at_ms = ? WHERE fingerprint = ?",
                now, row.get("fingerprint"));
        Map<String, Object> rule = EventSupport.rowOrNull(jdbc,
                "SELECT * FROM k8s_event_alert_rules WHERE id = ?", row.get("rule_id"));
        if (rule != null) {
            Map<String, Object> updatedAlert = requireAlertRow(id);
            notifier.deliver(updatedAlert, rule, now);
        }
        String namespace = FeatureJson.map(FeatureJson.string(row.get("labels_json"), "{}")).get("namespace") == null ? null
                : String.valueOf(FeatureJson.map(FeatureJson.string(row.get("labels_json"), "{}")).get("namespace"));
        audit.success("RESOLVE", ALERT_TYPE, String.valueOf(id), namespace, Map.of("id", id), Map.of("status", "RECOVERED"));
        return getAlert(id);
    }

    public Map<String, Object> evaluateNow() {
        return engine.evaluateAll(System.currentTimeMillis());
    }

    public Map<String, Object> evaluateRule(Map<String, Object> rule, long nowMs) {
        return engine.evaluateRule(rule, nowMs);
    }

    @Scheduled(fixedDelayString = "${kubepilot.observability.alert-evaluation-interval-ms:3000}")
    public void evaluateScheduled() {
        if (!properties.isEventSyncEnabled()) {
            return;
        }
        if (!evaluating.compareAndSet(false, true)) {
            return;
        }
        try {
            engine.evaluateAll(System.currentTimeMillis());
        } catch (Exception ex) {
            log.warn("Scheduled event alert evaluation failed: {}", ex.getMessage());
        } finally {
            evaluating.set(false);
        }
    }

    public void seedBuiltinRules() {
        String targetType = "local";
        String targetUrl = "";
        if (properties.getAlertmanagerUrl() != null && !properties.getAlertmanagerUrl().isBlank()) {
            targetType = "alertmanager";
            targetUrl = properties.getAlertmanagerUrl().trim();
        } else if (properties.getDefaultWebhookUrl() != null && !properties.getDefaultWebhookUrl().isBlank()) {
            targetType = "webhook";
            targetUrl = properties.getDefaultWebhookUrl().trim();
        }

        List<Map<String, Object>> seeds = new ArrayList<>();
        seeds.add(seed("k8s-oom", "OOM/内存异常", "SINGLE", "critical",
                Map.of("reason_regex", "OOM|OutOfMemory", "message_regex", "OOM|OutOfMemory", "regex_mode", "OR", "min_count", 1, "window_seconds", 300)));
        seeds.add(seed("k8s-container-restart", "容器反复重启", "COUNT", "warning",
                Map.of("reason_regex", "BackOff|CrashLoopBackOff", "threshold", 5, "window_seconds", 300)));
        seeds.add(seed("k8s-scheduling-storm", "调度失败风暴", "COUNT", "warning",
                Map.of("reason_regex", "FailedScheduling", "threshold", 10, "window_seconds", 300)));
        seeds.add(seed("k8s-node-not-ready", "节点失联/NotReady", "SINGLE", "critical",
                Map.of("reason_regex", "NodeNotReady|NodeUnreachable", "min_count", 1, "window_seconds", 300)));
        seeds.add(seed("k8s-probe-failure", "探测失败告警", "COUNT", "warning",
                Map.of("reason_regex", "Unhealthy", "threshold", 8, "window_seconds", 300)));

        long now = System.currentTimeMillis();
        for (Map<String, Object> seed : seeds) {
            String ruleKey = String.valueOf(seed.get("rule_key"));
            Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM k8s_event_alert_rules WHERE rule_key = ?", Integer.class, ruleKey);
            if (count != null && count > 0) {
                continue;
            }
            try {
                jdbc.update("INSERT INTO k8s_event_alert_rules (rule_key, name, mode, severity, enabled, builtin, "
                                + "conditions_json, dedupe_window_seconds, target_type, target_url, target_headers_json, "
                                + "created_by, created_at_ms, updated_at_ms) VALUES (?,?,?,?,TRUE,TRUE,?,300,?,?,'{}','local-dev',?,?)",
                        ruleKey, seed.get("name"), seed.get("mode"), seed.get("severity"),
                        FeatureJson.json(seed.get("conditions")), targetType, targetUrl, now, now);
            } catch (DuplicateKeyException ignored) {
                // Concurrent seed is fine.
            }
        }
    }

    private Map<String, Object> seed(String ruleKey, String name, String mode, String severity, Map<String, Object> conditions) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("rule_key", ruleKey);
        map.put("name", name);
        map.put("mode", mode);
        map.put("severity", severity);
        map.put("conditions", EventAlertRules.normalizeConditions(conditions));
        return map;
    }

    private Map<String, Object> alertToJson(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (!entry.getKey().endsWith("_json")) {
                out.put(entry.getKey(), entry.getValue());
            }
        }
        out.put("labels", FeatureJson.map(FeatureJson.string(row.get("labels_json"), "{}")));
        Map<String, Object> annotations = FeatureJson.map(FeatureJson.string(row.get("annotations_json"), "{}"));
        annotations.putIfAbsent("summary", FeatureJson.string(row.get("rule_name"), ""));
        annotations.putIfAbsent("description", FeatureJson.string(row.get("rule_name"), ""));
        annotations.putIfAbsent("match_count", FeatureJson.integer(row.get("occurrence_count"), 1));
        out.put("annotations", annotations);
        out.put("firing_at", FeatureJson.iso(EventSupport.asLong(row.get("firing_at_ms"))));
        out.put("resolved_at", FeatureJson.iso(EventSupport.asLong(row.get("resolved_at_ms"))));
        out.put("first_event_time", FeatureJson.iso(EventSupport.asLong(row.get("first_event_time_ms"))));
        out.put("last_event_time", FeatureJson.iso(EventSupport.asLong(row.get("last_event_time_ms"))));
        out.put("last_evaluated_at", FeatureJson.iso(EventSupport.asLong(row.get("last_evaluated_at_ms"))));
        out.put("last_notify_at", FeatureJson.iso(EventSupport.asLong(row.get("last_notify_at_ms"))));
        out.put("acknowledged_at", FeatureJson.iso(EventSupport.asLong(row.get("acknowledged_at_ms"))));
        out.put("next_retry_at", FeatureJson.iso(EventSupport.asLong(row.get("next_retry_at_ms"))));
        out.put("created_at", FeatureJson.iso(EventSupport.asLong(row.get("created_at_ms"))));
        out.put("updated_at", FeatureJson.iso(EventSupport.asLong(row.get("updated_at_ms"))));
        return out;
    }

    private Map<String, Object> requireRuleRow(long id) {
        Map<String, Object> row = EventSupport.rowOrNull(jdbc, "SELECT * FROM k8s_event_alert_rules WHERE id = ?", id);
        if (row == null) {
            throw FeatureException.notFound("Alert rule not found: " + id);
        }
        return row;
    }

    private Map<String, Object> requireAlertRow(long id) {
        Map<String, Object> row = EventSupport.rowOrNull(jdbc, "SELECT * FROM k8s_event_alerts WHERE id = ?", id);
        if (row == null) {
            throw FeatureException.notFound("Event alert not found: " + id);
        }
        return row;
    }
}
