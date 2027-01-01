package com.kubepilot.server.f3;

import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

import com.kubepilot.server.observability.FeatureJson;

public class EventAlertEngine {
    private static final Logger log = LoggerFactory.getLogger(EventAlertEngine.class);
    private static final int SCAN_LIMIT = 20_000;

    private record GroupMatch(String groupKey, String fingerprint, Map<String, Object> labels,
                              Map<String, Object> annotations, long firstEventTimeMs, long lastEventTimeMs,
                              int matchCount) {
    }

    private static final class Counters {
        int fired;
        int recovered;
        int sent;
        int failed;
    }

    private final JdbcTemplate jdbc;
    private final EventAlertNotifier notifier;

    public EventAlertEngine(JdbcTemplate jdbc, EventAlertNotifier notifier) {
        this.jdbc = jdbc;
        this.notifier = notifier;
    }

    public Map<String, Object> evaluateAll(long nowMs) {
        List<Map<String, Object>> rules = EventSupport.rows(jdbc,
                "SELECT * FROM k8s_event_alert_rules WHERE enabled = TRUE ORDER BY id ASC");
        int evaluated = 0;
        int recovered = 0;
        int sent = 0;
        int failed = 0;
        for (Map<String, Object> rule : rules) {
            try {
                Map<String, Object> stats = evaluateRule(rule, nowMs);
                evaluated++;
                recovered += FeatureJson.integer(stats.get("recovered"), 0);
                sent += FeatureJson.integer(stats.get("notifications_sent"), 0);
                failed += FeatureJson.integer(stats.get("notifications_failed"), 0);
            } catch (Exception ex) {
                log.warn("Event alert rule {} evaluation failed: {}", rule.get("rule_key"), ex.getMessage(), ex);
            }
        }
        Long firing = jdbc.queryForObject("SELECT COUNT(*) FROM k8s_event_alerts WHERE status = 'FIRING'", Long.class);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("evaluated", evaluated);
        out.put("firing", firing == null ? 0L : firing);
        out.put("recovered", recovered);
        out.put("notifications_sent", sent);
        out.put("notifications_failed", failed);
        return out;
    }

    public Map<String, Object> evaluateRule(Map<String, Object> rule, long nowMs) {
        long ruleId = FeatureJson.longValue(rule.get("id"), 0L);
        String ruleKey = FeatureJson.string(rule.get("rule_key"), "");
        String ruleName = FeatureJson.string(rule.get("name"), ruleKey);
        String mode = FeatureJson.string(rule.get("mode"), "SINGLE").toUpperCase(java.util.Locale.ROOT);
        String severity = FeatureJson.string(rule.get("severity"), "warning").toLowerCase(java.util.Locale.ROOT);
        Map<String, Object> conditions = EventAlertRules.conditionsOf(rule);

        int windowSeconds = Math.max(1, FeatureJson.integer(conditions.get("window_seconds"), 300));
        int minCount = Math.max(1, FeatureJson.integer(conditions.get("min_count"), 1));
        int threshold = Math.max(1, FeatureJson.integer(conditions.get("threshold"), 5));
        int forSeconds = Math.max(0, FeatureJson.integer(conditions.get("for_seconds"), 0));
        int recoverSeconds = Math.max(0, FeatureJson.integer(conditions.get("recover_seconds"), 30));
        int fireLimit = mode.equals("COUNT") ? threshold : minCount;

        Pattern reasonPattern = EventSupport.compileRegex(FeatureJson.string(conditions.get("reason_regex"), ""), "reason_regex");
        Pattern messagePattern = EventSupport.compileRegex(FeatureJson.string(conditions.get("message_regex"), ""), "message_regex");
        List<String> groupBy = conditions.containsKey("group_by") && conditions.get("group_by") != null
                ? EventSupport.toStringList(conditions.get("group_by")) : List.of("namespace", "reason");
        Map<String, Object> extraLabels = FeatureJson.asMap(conditions.get("labels"));

        StringBuilder where = new StringBuilder(" WHERE COALESCE(last_time_ms, ingest_time_ms) >= ? AND COALESCE(last_time_ms, ingest_time_ms) <= ?");
        List<Object> args = new ArrayList<>();
        args.add(nowMs - windowSeconds * 1000L);
        args.add(nowMs + 300_000L);
        appendInFilter(where, args, "namespace", conditions.get("namespaces"));
        appendInFilter(where, args, "type", conditions.get("types"));
        appendInFilter(where, args, "category", conditions.get("categories"));
        appendInFilter(where, args, "involved_kind", conditions.get("involved_kinds"));

        List<Map<String, Object>> candidates = EventSupport.rows(jdbc,
                "SELECT * FROM k8s_events" + where + " ORDER BY COALESCE(last_time_ms, ingest_time_ms) DESC, id DESC LIMIT " + SCAN_LIMIT,
                args.toArray());
        Map<String, List<Map<String, Object>>> grouped = new LinkedHashMap<>();
        Map<String, Map<String, Object>> groupLabelsByKey = new LinkedHashMap<>();
        int matchedEvents = 0;
        for (Map<String, Object> row : candidates) {
            if (!EventAlertRules.matchesConditions(row, conditions, reasonPattern, messagePattern)) {
                continue;
            }
            matchedEvents++;
            Map<String, Object> baseLabels = EventAlertRules.groupLabels(row, groupBy, null, severity, ruleKey);
            String groupKey = EventAlertRules.groupKeyOf(baseLabels, groupBy);
            grouped.computeIfAbsent(groupKey, k -> new ArrayList<>()).add(row);
            groupLabelsByKey.putIfAbsent(groupKey, EventAlertRules.groupLabels(row, groupBy, extraLabels, severity, ruleKey));
        }

        List<Map<String, Object>> states = EventSupport.rows(jdbc,
                "SELECT * FROM k8s_event_alert_states WHERE rule_id = ?", ruleId);
        Map<String, Map<String, Object>> stateByFingerprint = new LinkedHashMap<>();
        for (Map<String, Object> state : states) {
            stateByFingerprint.put(String.valueOf(state.get("fingerprint")), state);
        }

        Long silenceUntilObj = EventSupport.asLong(rule.get("silence_until_ms"));
        boolean silenced = silenceUntilObj != null && silenceUntilObj > nowMs;
        Counters counters = new Counters();
        List<GroupMatch> matches = new ArrayList<>();
        Map<String, GroupMatch> matchByFingerprint = new LinkedHashMap<>();

        for (Map.Entry<String, List<Map<String, Object>>> entry : grouped.entrySet()) {
            List<Map<String, Object>> rows = entry.getValue();
            Map<String, Object> labels = groupLabelsByKey.get(entry.getKey());
            String fingerprint = FeatureJson.digest(Map.of("rule_key", ruleKey, "labels", labels));
            long lastEvent = 0L;
            long firstEvent = Long.MAX_VALUE;
            for (Map<String, Object> row : rows) {
                Long t = EventSupport.asLong(row.get("last_time_ms"));
                if (t == null) {
                    t = EventSupport.asLong(row.get("ingest_time_ms"));
                }
                if (t != null) {
                    lastEvent = Math.max(lastEvent, t);
                    firstEvent = Math.min(firstEvent, t);
                }
            }
            if (firstEvent == Long.MAX_VALUE) {
                firstEvent = lastEvent;
            }
            Map<String, Object> sample = EventSupport.formatEvent(rows.get(0), false);
            sample.put("message", EventSupport.truncate(String.valueOf(sample.get("message")), 500));
            int matchCount = rows.size();

            Map<String, Object> annotations = new LinkedHashMap<>();
            annotations.put("summary", ruleName + " 触发：分组 " + entry.getKey() + " 匹配 " + matchCount + " 条事件");
            annotations.put("description", "规则 " + ruleKey + "（" + mode + "）在最近 " + windowSeconds + "s 窗口内分组 "
                    + entry.getKey() + " 匹配 " + matchCount + " 条事件，阈值 " + fireLimit);
            annotations.put("sample_event", sample);
            annotations.put("match_count", matchCount);
            annotations.put("group_key", entry.getKey());

            GroupMatch match = new GroupMatch(entry.getKey(), fingerprint, labels, annotations, firstEvent, lastEvent, matchCount);
            matches.add(match);
            matchByFingerprint.put(fingerprint, match);
        }

        Map<String, Map<String, Object>> stateSnapshot = new LinkedHashMap<>(stateByFingerprint);
        for (GroupMatch match : matches) {
            Map<String, Object> existingState = stateByFingerprint.get(match.fingerprint());
            Map<String, Object> active = findActiveAlert(match.fingerprint());
            Long pendingSince = existingState == null ? null : EventSupport.asLong(existingState.get("pending_since_ms"));
            boolean forSatisfied;
            if (active != null || forSeconds <= 0) {
                forSatisfied = true;
            } else {
                if (pendingSince == null) {
                    pendingSince = nowMs;
                }
                forSatisfied = (nowMs - pendingSince) >= forSeconds * 1000L;
            }

            Long existingFirst = existingState == null ? null : EventSupport.asLong(existingState.get("first_matched_at_ms"));
            long firstMatched = existingFirst != null ? existingFirst : nowMs;
            Long activeId = active != null ? Long.valueOf(FeatureJson.longValue(active.get("id"), 0L))
                    : existingState == null ? null : EventSupport.asLong(existingState.get("active_alert_id"));
            upsertState(match.fingerprint(), ruleId, match.groupKey(), match.labels(), firstMatched,
                    nowMs, match.lastEventTimeMs(), activeId, pendingSince, nowMs);

            if (!forSatisfied) {
                continue;
            }
            if (active != null) {
                long alertId = FeatureJson.longValue(active.get("id"), 0L);
                Map<String, Object> mergedAnnotations = new LinkedHashMap<>(
                        FeatureJson.map(FeatureJson.string(active.get("annotations_json"), "{}")));
                mergedAnnotations.putAll(match.annotations());
                jdbc.update("UPDATE k8s_event_alerts SET last_event_time_ms = ?, last_evaluated_at_ms = ?, "
                                + "occurrence_count = occurrence_count + 1, annotations_json = ?, labels_json = ?, updated_at_ms = ? WHERE id = ?",
                        match.lastEventTimeMs(), nowMs, FeatureJson.json(mergedAnnotations),
                        FeatureJson.json(match.labels()), nowMs, alertId);
                jdbc.update("UPDATE k8s_event_alert_states SET active_alert_id = ?, pending_since_ms = ? WHERE fingerprint = ?",
                        alertId, pendingSince, match.fingerprint());

                String notifyStatus = FeatureJson.string(active.get("notification_status"), "");
                if (silenced) {
                    notifier.markSuppressed(alertId, nowMs);
                } else if ("SUPPRESSED".equals(notifyStatus)) {
                    Map<String, Object> refreshed = new LinkedHashMap<>(active);
                    refreshed.put("labels_json", FeatureJson.json(match.labels()));
                    refreshed.put("annotations_json", FeatureJson.json(mergedAnnotations));
                    deliverAndCount(refreshed, rule, nowMs, counters);
                }
            } else {
                long newId = insertAlert(match, ruleId, ruleKey, ruleName, mode, severity, silenced, nowMs);
                jdbc.update("UPDATE k8s_event_alert_states SET active_alert_id = ? WHERE fingerprint = ?",
                        newId, match.fingerprint());
                if (ruleId > 0) {
                    jdbc.update("UPDATE k8s_event_alert_rules SET last_triggered_at_ms = ? WHERE id = ?", nowMs, ruleId);
                }
                counters.fired++;
                if (!silenced) {
                    Map<String, Object> inserted = EventSupport.rowOrNull(jdbc,
                            "SELECT * FROM k8s_event_alerts WHERE id = ?", newId);
                    if (inserted != null) {
                        deliverAndCount(inserted, rule, nowMs, counters);
                    }
                }
            }
        }

        for (Map.Entry<String, Map<String, Object>> entry : stateSnapshot.entrySet()) {
            if (matchByFingerprint.containsKey(entry.getKey())) {
                continue;
            }
            String fingerprint = entry.getKey();
            Map<String, Object> state = entry.getValue();
            Map<String, Object> active = findActiveAlert(fingerprint);
            if (active == null) {
                if (state.get("pending_since_ms") != null) {
                    jdbc.update("UPDATE k8s_event_alert_states SET pending_since_ms = NULL, updated_at_ms = ? WHERE fingerprint = ?",
                            nowMs, fingerprint);
                }
                continue;
            }
            Long lastMatched = EventSupport.asLong(state.get("last_matched_at_ms"));
            long reference = lastMatched != null ? lastMatched : nowMs;
            if (recoverSeconds == 0 || nowMs - reference >= recoverSeconds * 1000L) {
                long alertId = FeatureJson.longValue(active.get("id"), 0L);
                int updated = jdbc.update("UPDATE k8s_event_alerts SET status = 'RECOVERED', resolved_at_ms = ?, "
                        + "last_evaluated_at_ms = ?, updated_at_ms = ? WHERE id = ? AND status = 'FIRING'",
                        nowMs, nowMs, nowMs, alertId);
                jdbc.update("UPDATE k8s_event_alert_states SET active_alert_id = NULL, pending_since_ms = NULL, updated_at_ms = ? WHERE fingerprint = ?",
                        nowMs, fingerprint);
                if (updated > 0) {
                    counters.recovered++;
                    String targetType = FeatureJson.string(rule.get("target_type"), "local");
                    if (targetType.equals("local") || !silenced) {
                        Map<String, Object> recoveredAlert = new LinkedHashMap<>(active);
                        recoveredAlert.put("status", "RECOVERED");
                        recoveredAlert.put("resolved_at_ms", nowMs);
                        deliverAndCount(recoveredAlert, rule, nowMs, counters);
                    }
                }
            }
        }

        if (FeatureJson.bool(rule.get("enabled"), true)) {
            retryDue(nowMs, ruleId > 0 ? ruleId : null, rule, counters);
        }

        Long firingCount = ruleId > 0
                ? jdbc.queryForObject("SELECT COUNT(*) FROM k8s_event_alerts WHERE rule_id = ? AND status = 'FIRING'", Long.class, ruleId)
                : jdbc.queryForObject("SELECT COUNT(*) FROM k8s_event_alerts WHERE rule_key = ? AND status = 'FIRING'", Long.class, ruleKey);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rule_id", ruleId);
        out.put("rule_key", ruleKey);
        out.put("evaluated", 1);
        out.put("matched_groups", matches.size());
        out.put("matched_events", matchedEvents);
        out.put("firing", firingCount == null ? 0L : firingCount);
        out.put("fired", counters.fired);
        out.put("recovered", counters.recovered);
        out.put("notifications_sent", counters.sent);
        out.put("notifications_failed", counters.failed);
        return out;
    }

    public void retryDueForRule(long nowMs, long ruleId) {
        Map<String, Object> rule = EventSupport.rowOrNull(jdbc,
                "SELECT * FROM k8s_event_alert_rules WHERE id = ?", ruleId);
        if (rule == null) {
            return;
        }
        Counters counters = new Counters();
        retryDue(nowMs, ruleId, rule, counters);
    }

    private void retryDue(long nowMs, Long ruleIdFilter, Map<String, Object> rule, Counters counters) {
        String sql = "SELECT * FROM k8s_event_alerts WHERE notification_status = 'FAILED' AND next_retry_at_ms IS NOT NULL AND next_retry_at_ms <= ?"
                + (ruleIdFilter != null ? " AND rule_id = ?" : "") + " ORDER BY next_retry_at_ms ASC LIMIT 200";
        List<Map<String, Object>> due = ruleIdFilter != null
                ? EventSupport.rows(jdbc, sql, nowMs, ruleIdFilter)
                : EventSupport.rows(jdbc, sql, nowMs);
        Long silenceUntil = EventSupport.asLong(rule.get("silence_until_ms"));
        boolean silenced = silenceUntil != null && silenceUntil > nowMs;
        for (Map<String, Object> alert : due) {
            if ("FIRING".equals(alert.get("status")) && silenced) {
                notifier.markSuppressed(FeatureJson.longValue(alert.get("id"), 0L), nowMs);
                continue;
            }
            deliverAndCount(alert, rule, nowMs, counters);
        }
    }

    private void deliverAndCount(Map<String, Object> alert, Map<String, Object> rule, long nowMs, Counters counters) {
        boolean ok = notifier.deliver(alert, rule, nowMs);
        if (ok) {
            counters.sent++;
        } else {
            counters.failed++;
        }
    }

    private Map<String, Object> findActiveAlert(String fingerprint) {
        return EventSupport.rowOrNull(jdbc,
                "SELECT * FROM k8s_event_alerts WHERE fingerprint = ? AND status = 'FIRING' ORDER BY id DESC LIMIT 1",
                fingerprint);
    }

    private void upsertState(String fingerprint, long ruleId, String groupKey, Map<String, Object> labels,
                             long firstMatched, long lastMatched, Long latestEvent, Long activeId,
                             Long pendingSince, long nowMs) {
        String labelsJson = FeatureJson.json(labels);
        int updated = jdbc.update("UPDATE k8s_event_alert_states SET rule_id = ?, group_key = ?, labels_json = ?, "
                        + "first_matched_at_ms = ?, last_matched_at_ms = ?, latest_event_time_ms = ?, active_alert_id = ?, "
                        + "pending_since_ms = ?, updated_at_ms = ? WHERE fingerprint = ?",
                ruleId, groupKey, labelsJson, firstMatched, lastMatched, latestEvent, activeId, pendingSince, nowMs, fingerprint);
        if (updated == 0) {
            try {
                jdbc.update("INSERT INTO k8s_event_alert_states (fingerprint, rule_id, group_key, labels_json, "
                                + "first_matched_at_ms, last_matched_at_ms, latest_event_time_ms, active_alert_id, pending_since_ms, updated_at_ms) "
                                + "VALUES (?,?,?,?,?,?,?,?,?,?)",
                        fingerprint, ruleId, groupKey, labelsJson, firstMatched, lastMatched, latestEvent, activeId, pendingSince, nowMs);
            } catch (DuplicateKeyException ignored) {
                jdbc.update("UPDATE k8s_event_alert_states SET rule_id = ?, group_key = ?, labels_json = ?, "
                                + "first_matched_at_ms = ?, last_matched_at_ms = ?, latest_event_time_ms = ?, active_alert_id = ?, "
                                + "pending_since_ms = ?, updated_at_ms = ? WHERE fingerprint = ?",
                        ruleId, groupKey, labelsJson, firstMatched, lastMatched, latestEvent, activeId, pendingSince, nowMs, fingerprint);
            }
        }
    }

    private long insertAlert(GroupMatch match, long ruleId, String ruleKey, String ruleName, String mode,
                             String severity, boolean silenced, long nowMs) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        String notificationStatus = silenced ? "SUPPRESSED" : "PENDING";
        jdbc.update(connection -> {
            var ps = connection.prepareStatement("INSERT INTO k8s_event_alerts (fingerprint, dedupe_key, rule_id, "
                            + "rule_key, rule_name, mode, severity, status, acknowledged, labels_json, annotations_json, "
                            + "first_event_time_ms, last_event_time_ms, firing_at_ms, last_evaluated_at_ms, occurrence_count, "
                            + "notification_status, notification_attempts, notify_error, created_at_ms, updated_at_ms) "
                            + "VALUES (?,?,?,?,?,?,?,'FIRING',FALSE,?,?,?,?,?,?,1,?,0,'',?,?)", new String[]{"id"});
            EventSupport.bind(ps, match.fingerprint(), EventSupport.truncate(ruleKey + ":" + match.fingerprint(), 255),
                    ruleId, ruleKey, ruleName, mode, severity, FeatureJson.json(match.labels()),
                    FeatureJson.json(match.annotations()), match.firstEventTimeMs(), match.lastEventTimeMs(),
                    nowMs, nowMs, notificationStatus, nowMs, nowMs);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key != null) {
            return key.longValue();
        }
        Map<String, Object> row = EventSupport.rowOrNull(jdbc,
                "SELECT id FROM k8s_event_alerts WHERE fingerprint = ? ORDER BY id DESC LIMIT 1", match.fingerprint());
        return row == null ? 0L : FeatureJson.longValue(row.get("id"), 0L);
    }

    private void appendInFilter(StringBuilder where, List<Object> args, String column, Object valuesObj) {
        List<String> values = EventSupport.toStringList(valuesObj);
        if (values.isEmpty()) {
            return;
        }
        if (values.size() > 500) {
            values = values.subList(0, 500);
        }
        where.append(" AND ").append(column).append(" IN (");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                where.append(',');
            }
            where.append('?');
            args.add(values.get(i));
        }
        where.append(')');
    }

}
