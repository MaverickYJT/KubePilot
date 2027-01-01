package com.kubepilot.server.f3;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.observability.FeatureJson;
import com.kubepilot.server.observability.WebhookSender;

public final class EventAlertRules {
    private static final List<String> LIST_FIELDS = List.of(
            "namespaces", "types", "reasons", "involved_kinds", "workload_names", "pod_names", "categories");

    private EventAlertRules() {
    }

    public static Map<String, Object> conditionsOf(Map<String, Object> rule) {
        if (rule.get("conditions") instanceof Map<?, ?>) {
            return FeatureJson.asMap(rule.get("conditions"));
        }
        return FeatureJson.map(FeatureJson.string(rule.get("conditions_json"), "{}"));
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> headersOf(Map<String, Object> rule) {
        if (rule.get("target_headers") instanceof Map<?, ?>) {
            return FeatureJson.asMap(rule.get("target_headers"));
        }
        return FeatureJson.map(FeatureJson.string(rule.get("target_headers_json"), "{}"));
    }

    public static Map<String, Object> normalizeConditions(Map<String, Object> raw) {
        Map<String, Object> source = raw == null ? Map.of() : raw;
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : LIST_FIELDS) {
            out.put(key, EventSupport.toStringList(source.get(key)));
        }
        List<String> groupBy = source.containsKey("group_by") && source.get("group_by") != null
                ? EventSupport.toStringList(source.get("group_by")) : new ArrayList<>(List.of("namespace", "reason"));
        out.put("group_by", groupBy);

        String reasonRegex = FeatureJson.string(source.get("reason_regex"), "");
        String messageRegex = FeatureJson.string(source.get("message_regex"), "");
        EventSupport.compileRegex(reasonRegex, "reason_regex");
        EventSupport.compileRegex(messageRegex, "message_regex");
        out.put("reason_regex", reasonRegex);
        out.put("message_regex", messageRegex);
        String regexMode = FeatureJson.string(source.get("regex_mode"), "AND").toUpperCase(Locale.ROOT);
        if (!regexMode.equals("AND") && !regexMode.equals("OR")) {
            throw FeatureException.badRequest("regex_mode must be AND or OR");
        }
        out.put("regex_mode", regexMode);

        int windowSeconds = FeatureJson.integer(source.get("window_seconds"), 300);
        if (windowSeconds < 30 || windowSeconds > 86_400) {
            throw FeatureException.badRequest("window_seconds must be between 30 and 86400");
        }
        int threshold = FeatureJson.integer(source.get("threshold"), 5);
        if (threshold < 1 || threshold > 100_000) {
            throw FeatureException.badRequest("threshold must be between 1 and 100000");
        }
        int minCount = FeatureJson.integer(source.get("min_count"), 1);
        if (minCount < 1 || minCount > 100_000) {
            throw FeatureException.badRequest("min_count must be between 1 and 100000");
        }
        int forSeconds = FeatureJson.integer(source.get("for_seconds"), 0);
        if (forSeconds < 0 || forSeconds > 604_800) {
            throw FeatureException.badRequest("for_seconds must be between 0 and 604800");
        }
        int recoverSeconds = FeatureJson.integer(source.get("recover_seconds"), 30);
        if (recoverSeconds < 0 || recoverSeconds > 604_800) {
            throw FeatureException.badRequest("recover_seconds must be between 0 and 604800");
        }
        out.put("window_seconds", windowSeconds);
        out.put("threshold", threshold);
        out.put("min_count", minCount);
        out.put("for_seconds", forSeconds);
        out.put("recover_seconds", recoverSeconds);
        out.put("labels", FeatureJson.asMap(source.get("labels")));
        return out;
    }

    public static Map<String, Object> normalizeRuleInput(Map<String, Object> body, Map<String, Object> existing,
                                                         WebhookSender webhookSender) {
        if (body == null) {
            throw FeatureException.badRequest("Request body is required");
        }
        String ruleKey = body.containsKey("rule_key") ? FeatureJson.string(body.get("rule_key"), "").trim()
                : existing == null ? "" : FeatureJson.string(existing.get("rule_key"), "").trim();
        if (ruleKey.isEmpty() || ruleKey.length() > 128) {
            throw FeatureException.badRequest("rule_key is required and must be at most 128 characters");
        }
        String name = body.containsKey("name") ? FeatureJson.string(body.get("name"), "").trim()
                : existing == null ? ruleKey : FeatureJson.string(existing.get("name"), ruleKey);
        if (name.isEmpty() || name.length() > 128) {
            throw FeatureException.badRequest("name is required and must be at most 128 characters");
        }
        String mode = FeatureJson.string(body.getOrDefault("mode",
                existing == null ? "SINGLE" : existing.get("mode")), "SINGLE").toUpperCase(Locale.ROOT);
        if (!mode.equals("SINGLE") && !mode.equals("COUNT")) {
            throw FeatureException.badRequest("mode must be SINGLE or COUNT");
        }
        String severity = FeatureJson.string(body.getOrDefault("severity",
                existing == null ? "warning" : existing.get("severity")), "warning").toLowerCase(Locale.ROOT);
        if (!Set.of("critical", "warning", "info").contains(severity)) {
            throw FeatureException.badRequest("severity must be critical, warning or info");
        }
        boolean enabled = body.containsKey("enabled") ? FeatureJson.bool(body.get("enabled"), true)
                : existing == null || FeatureJson.bool(existing.get("enabled"), true);

        Map<String, Object> mergedConditions = existing == null ? new LinkedHashMap<>()
                : new LinkedHashMap<>(conditionsOf(existing));
        if (body.get("conditions") != null) {
            mergedConditions.putAll(FeatureJson.asMap(body.get("conditions")));
        }
        Map<String, Object> conditions = normalizeConditions(mergedConditions);

        int dedupe = FeatureJson.integer(body.containsKey("dedupe_window_seconds") ? body.get("dedupe_window_seconds")
                : existing == null ? 300 : existing.get("dedupe_window_seconds"), 300);
        if (dedupe < 0 || dedupe > 86_400) {
            throw FeatureException.badRequest("dedupe_window_seconds must be between 0 and 86400");
        }
        String targetType = FeatureJson.string(body.getOrDefault("target_type",
                existing == null ? "local" : existing.get("target_type")), "local").toLowerCase(Locale.ROOT);
        if (!Set.of("local", "alertmanager", "webhook").contains(targetType)) {
            throw FeatureException.badRequest("target_type must be local, alertmanager or webhook");
        }
        String targetUrl = body.containsKey("target_url") ? FeatureJson.string(body.get("target_url"), "").trim()
                : existing == null ? "" : FeatureJson.string(existing.get("target_url"), "").trim();
        if (!targetType.equals("local") && targetUrl.isEmpty()) {
            throw FeatureException.badRequest("target_url is required when target_type is not local");
        }
        if (!targetUrl.isEmpty()) {
            webhookSender.validateTarget(targetUrl);
        }

        Map<String, Object> targetHeaders = body.containsKey("target_headers") && body.get("target_headers") != null
                ? FeatureJson.asMap(body.get("target_headers"))
                : existing == null ? new LinkedHashMap<>() : headersOf(existing);
        for (Map.Entry<String, Object> entry : targetHeaders.entrySet()) {
            String k = entry.getKey();
            String v = entry.getValue() == null ? "" : String.valueOf(entry.getValue());
            if (k == null || !k.matches("[A-Za-z0-9-]{1,64}") || v.contains("\r") || v.contains("\n")) {
                throw FeatureException.badRequest("Invalid target header name or value: " + k);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rule_key", ruleKey);
        out.put("name", name);
        out.put("mode", mode);
        out.put("severity", severity);
        out.put("enabled", enabled);
        out.put("conditions", conditions);
        out.put("dedupe_window_seconds", dedupe);
        out.put("target_type", targetType);
        out.put("target_url", targetUrl);
        out.put("target_headers", targetHeaders);
        return out;
    }

    public static Map<String, Object> ruleToJson(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            String key = entry.getKey();
            if (key.endsWith("_json")) {
                continue;
            }
            out.put(key, entry.getValue());
        }
        out.put("conditions", conditionsOf(row));
        out.put("target_headers", EventSupport.redactHeaders(headersOf(row)));
        out.put("silence_until", FeatureJson.iso(EventSupport.asLong(row.get("silence_until_ms"))));
        out.put("created_at", FeatureJson.iso(EventSupport.asLong(row.get("created_at_ms"))));
        out.put("updated_at", FeatureJson.iso(EventSupport.asLong(row.get("updated_at_ms"))));
        out.put("last_triggered_at", FeatureJson.iso(EventSupport.asLong(row.get("last_triggered_at_ms"))));
        return out;
    }

    public static boolean matchesConditions(Map<String, Object> event, Map<String, Object> conditions,
                                            Pattern reasonPattern, Pattern messagePattern) {
        if (!matchesList(conditions.get("namespaces"), event.get("namespace"))) {
            return false;
        }
        if (!matchesList(conditions.get("types"), event.get("type"))) {
            return false;
        }
        if (!matchesList(conditions.get("reasons"), event.get("reason"))) {
            return false;
        }
        if (!matchesList(conditions.get("involved_kinds"), event.get("involved_kind"))) {
            return false;
        }
        if (!matchesList(conditions.get("workload_names"), event.get("workload_name"))) {
            return false;
        }
        if (!matchesList(conditions.get("pod_names"), event.get("pod_name"))) {
            return false;
        }
        if (!matchesList(conditions.get("categories"), event.get("category"))) {
            return false;
        }
        String reason = FeatureJson.string(event.get("reason"), "");
        String message = FeatureJson.string(event.get("message"), "");
        boolean hasReasonRe = reasonPattern != null;
        boolean hasMessageRe = messagePattern != null;
        if (hasReasonRe || hasMessageRe) {
            if ("OR".equalsIgnoreCase(FeatureJson.string(conditions.get("regex_mode"), "AND"))) {
                boolean ok = (hasReasonRe && reasonPattern.matcher(reason).find())
                        || (hasMessageRe && messagePattern.matcher(message).find());
                if (!ok) {
                    return false;
                }
            } else {
                if (hasReasonRe && !reasonPattern.matcher(reason).find()) {
                    return false;
                }
                if (hasMessageRe && !messagePattern.matcher(message).find()) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean matchesList(Object conditionList, Object value) {
        List<String> values = EventSupport.toStringList(conditionList);
        if (values.isEmpty()) {
            return true;
        }
        String actual = value == null ? "" : String.valueOf(value);
        return values.contains(actual);
    }

    public static Map<String, Object> groupLabels(Map<String, Object> event, List<String> groupBy,
                                                  Map<String, Object> extraLabels, String severity, String ruleKey) {
        Map<String, Object> labels = new LinkedHashMap<>();
        Map<String, Object> eventLabels = event.get("labels") instanceof Map<?, ?>
                ? FeatureJson.asMap(event.get("labels")) : FeatureJson.map(FeatureJson.string(event.get("labels_json"), "{}"));
        List<String> keys = groupBy == null ? List.of("namespace", "reason") : groupBy;
        for (String key : keys) {
            Object val = event.containsKey(key) && event.get(key) != null ? event.get(key) : eventLabels.get(key);
            labels.put(key, val == null ? "" : String.valueOf(val));
        }
        if (extraLabels != null) {
            for (Map.Entry<String, Object> entry : extraLabels.entrySet()) {
                labels.put(entry.getKey(), entry.getValue() == null ? "" : String.valueOf(entry.getValue()));
            }
        }
        labels.put("severity", severity);
        labels.put("alertname", ruleKey);
        return labels;
    }

    public static String groupKeyOf(Map<String, Object> labels, List<String> groupBy) {
        List<String> keys = new ArrayList<>(groupBy == null ? List.of("namespace", "reason") : groupBy);
        java.util.Collections.sort(keys);
        StringBuilder sb = new StringBuilder();
        for (String k : keys) {
            if (!sb.isEmpty()) {
                sb.append(',');
            }
            sb.append(k).append('=').append(labels.getOrDefault(k, ""));
        }
        return EventSupport.truncate(sb.toString(), 500);
    }
}
