package com.kubepilot.server.f3;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import org.springframework.jdbc.core.JdbcTemplate;

import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.observability.FeatureJson;

public final class EventSupport {
    public static final List<String> CATEGORIES = List.of(
            "scheduling", "lifecycle", "health", "network", "storage", "security", "workload", "node", "other");

    public static final Map<String, String> CATEGORY_LABELS = new LinkedHashMap<>();

    static {
        CATEGORY_LABELS.put("scheduling", "调度");
        CATEGORY_LABELS.put("lifecycle", "生命周期");
        CATEGORY_LABELS.put("health", "健康检查与异常");
        CATEGORY_LABELS.put("network", "网络");
        CATEGORY_LABELS.put("storage", "存储");
        CATEGORY_LABELS.put("security", "安全与权限");
        CATEGORY_LABELS.put("workload", "工作负载");
        CATEGORY_LABELS.put("node", "节点");
        CATEGORY_LABELS.put("other", "其他");
    }

    private static final List<String[]> CATEGORY_RULES = List.of(
            new String[]{"scheduling", "FailedScheduling", "Scheduling", "Insufficient"},
            new String[]{"lifecycle", "BackOff", "Killing", "Created", "Started", "Pulled", "Pulling", "FailedMount", "Unmount", "Container"},
            new String[]{"health", "OOM", "Unhealthy", "Probe", "Health", "Liveness", "Readiness", "Failed", "Error", "Crash"},
            new String[]{"network", "Network", "CNI", "Endpoint", "IP", "Service"},
            new String[]{"storage", "Volume", "Mount", "PVC", "PersistentVolume", "Storage"},
            new String[]{"security", "Forbidden", "Unauthorized", "RBAC", "Security", "Secret", "Policy"}
    );

    private static final Set<String> WORKLOAD_KINDS = Set.of(
            "deployment", "replicaset", "statefulset", "daemonset", "job", "cronjob");

    private static final List<String> EXACT_FILTERS = List.of(
            "namespace", "type", "reason", "category", "involved_kind", "involved_name",
            "pod_name", "workload_kind", "workload_name", "node_name");

    private EventSupport() {
    }

    public static String categorize(Map<String, Object> item) {
        String reason = FeatureJson.string(item.get("reason"), "");
        String message = FeatureJson.string(item.get("message"), "");
        String kind = FeatureJson.string(item.get("involved_kind"), "").toLowerCase(Locale.ROOT);
        String workloadKind = FeatureJson.string(item.get("workload_kind"), "").trim();
        String reasonUpper = reason.toUpperCase(Locale.ROOT);
        String messageUpper = message.toUpperCase(Locale.ROOT);

        if (containsOom(reasonUpper) || containsOom(messageUpper)) {
            return "health";
        }
        for (String[] rule : CATEGORY_RULES) {
            if (containsKeyword(reasonUpper, rule)) {
                return rule[0];
            }
        }
        for (String[] rule : CATEGORY_RULES) {
            if (containsMessageKeyword(messageUpper, rule)) {
                return rule[0];
            }
        }
        if (WORKLOAD_KINDS.contains(kind) || !workloadKind.isEmpty()) {
            return "workload";
        }
        if (kind.equals("node") || reasonUpper.contains("NODE")) {
            return "node";
        }
        return "other";
    }

    private static boolean containsOom(String upper) {
        return upper.contains("OOM") || upper.contains("OUTOFMEMORY") || upper.contains("OUT OF MEMORY");
    }

    private static boolean containsKeyword(String reasonUpper, String[] rule) {
        for (int i = 1; i < rule.length; i++) {
            String kw = rule[i].toUpperCase(Locale.ROOT);
            if (kw.equals("IP")) {
                if (Pattern.compile("\\bIP\\b").matcher(reasonUpper).find()) {
                    return true;
                }
            } else if (reasonUpper.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsMessageKeyword(String messageUpper, String[] rule) {
        for (int i = 1; i < rule.length; i++) {
            String kw = rule[i].toUpperCase(Locale.ROOT);
            if (kw.equals("IP") || kw.equals("CONTAINER") || kw.equals("SERVICE") || kw.equals("ERROR")) {
                continue;
            }
            if (messageUpper.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    public static List<String> toStringList(Object value) {
        if (value == null) {
            return new ArrayList<>();
        }
        if (value instanceof String s) {
            return s.isBlank() ? new ArrayList<>() : new ArrayList<>(List.of(s.trim()));
        }
        List<String> list = FeatureJson.stringList(value);
        List<String> cleaned = new ArrayList<>();
        for (String item : list) {
            String trimmed = item.trim();
            if (!trimmed.isEmpty()) {
                cleaned.add(trimmed);
            }
        }
        return cleaned;
    }

    public static Pattern compileRegex(String regex, String fieldName) {
        if (regex == null || regex.isBlank()) {
            return null;
        }
        if (regex.length() > 512) {
            throw FeatureException.badRequest(fieldName + " length must not exceed 512");
        }
        try {
            return Pattern.compile(regex);
        } catch (PatternSyntaxException ex) {
            throw FeatureException.badRequest("Invalid " + fieldName + ": " + ex.getDescription());
        }
    }

    public static List<Map<String, Object>> rows(JdbcTemplate jdbc, String sql, Object... args) {
        List<Map<String, Object>> raw = jdbc.query(sql, (org.springframework.jdbc.core.PreparedStatementSetter) (PreparedStatement ps) -> bind(ps, args),
                (rs, rowNum) -> {
                    Map<String, Object> map = new LinkedHashMap<>();
                    var meta = rs.getMetaData();
                    for (int i = 1; i <= meta.getColumnCount(); i++) {
                        map.put(meta.getColumnLabel(i).toLowerCase(Locale.ROOT), rs.getObject(i));
                    }
                    return map;
                });
        return raw;
    }

    public static Map<String, Object> rowOrNull(JdbcTemplate jdbc, String sql, Object... args) {
        List<Map<String, Object>> list = rows(jdbc, sql, args);
        return list.isEmpty() ? null : list.get(0);
    }

    public static void bind(PreparedStatement ps, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            Object arg = args[i];
            if (arg instanceof Boolean b) {
                ps.setBoolean(i + 1, b);
            } else if (arg instanceof Integer n) {
                ps.setInt(i + 1, n);
            } else if (arg instanceof Long n) {
                ps.setLong(i + 1, n);
            } else if (arg == null) {
                ps.setObject(i + 1, null);
            } else {
                ps.setObject(i + 1, arg);
            }
        }
    }

    public static Long asLong(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    public static Long positiveTime(Map<String, Object> item, String msKey, String textKey) {
        long direct = FeatureJson.longValue(item.get(msKey), 0L);
        if (direct > 0) {
            return direct;
        }
        Object text = item.get(textKey);
        if (text != null && !String.valueOf(text).isBlank()) {
            try {
                Long parsed = FeatureJson.epochMillis(text);
                if (parsed != null && parsed > 0) {
                    return parsed;
                }
            } catch (FeatureException ignored) {
                // Fall back to other time fields.
            }
        }
        return null;
    }

    public static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max);
    }

    public static Map<String, Object> redactHeaders(Map<String, Object> headers) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (headers == null) {
            return out;
        }
        for (Map.Entry<String, Object> entry : headers.entrySet()) {
            String key = entry.getKey() == null ? "" : entry.getKey();
            String lower = key.toLowerCase(Locale.ROOT);
            boolean secret = lower.contains("authorization") || lower.contains("token") || lower.contains("secret")
                    || lower.contains("password") || lower.contains("cookie") || lower.contains("apikey")
                    || lower.contains("api_key") || lower.contains("api-key") || lower.contains("credential")
                    || lower.contains("private");
            out.put(key, secret ? "[REDACTED]" : entry.getValue());
        }
        return out;
    }

    public record EventWhere(String sql, List<Object> args, Pattern reasonPattern, Pattern messagePattern) {
        public boolean hasRegex() {
            return reasonPattern != null || messagePattern != null;
        }
    }

    public static EventWhere buildEventWhere(Map<String, ?> query, boolean defaultLast24h, long nowMs) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (query != null) {
            for (String field : EXACT_FILTERS) {
                Object raw = query.get(field);
                if (raw != null && !String.valueOf(raw).isBlank()) {
                    where.append(" AND ").append(field).append(" = ?");
                    args.add(String.valueOf(raw));
                }
            }
            Object keyword = query.get("keyword");
            if (keyword != null && !String.valueOf(keyword).isBlank()) {
                String like = "%" + String.valueOf(keyword).toLowerCase(Locale.ROOT) + "%";
                where.append(" AND (LOWER(message) LIKE ? OR LOWER(reason) LIKE ? OR LOWER(involved_name) LIKE ? OR LOWER(pod_name) LIKE ?)");
                args.add(like);
                args.add(like);
                args.add(like);
                args.add(like);
            }
            Long start = parseTime(query.get("start"));
            Long end = parseTime(query.get("end"));
            if (start == null && defaultLast24h) {
                start = nowMs - 24L * 3600_000L;
            }
            if (start != null) {
                where.append(" AND COALESCE(last_time_ms, ingest_time_ms) >= ?");
                args.add(start);
            }
            if (end != null) {
                where.append(" AND COALESCE(last_time_ms, ingest_time_ms) <= ?");
                args.add(end);
            }
        }
        String reasonRegex = query == null ? null : str(query.get("reason_regex"));
        String messageRegex = query == null ? null : str(query.get("message_regex"));
        return new EventWhere(where.toString(), args,
                compileRegex(reasonRegex, "reason_regex"), compileRegex(messageRegex, "message_regex"));
    }

    public static boolean matchesEventRegex(Map<String, Object> row, Pattern reasonPattern, Pattern messagePattern) {
        if (reasonPattern != null && !reasonPattern.matcher(FeatureJson.string(row.get("reason"), "")).find()) {
            return false;
        }
        if (messagePattern != null && !messagePattern.matcher(FeatureJson.string(row.get("message"), "")).find()) {
            return false;
        }
        return true;
    }

    public static Map<String, Object> formatEvent(Map<String, Object> row, boolean includeRaw) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            String key = entry.getKey();
            if (key.equals("labels_json") || key.equals("raw_json") || key.endsWith("_json")) {
                continue;
            }
            out.put(key, entry.getValue());
        }
        Map<String, Object> labels = row.get("labels_json") != null
                ? FeatureJson.map(String.valueOf(row.get("labels_json"))) : new LinkedHashMap<>();
        out.put("labels", labels);
        Long firstTime = asLong(row.get("first_time_ms"));
        Long lastTime = asLong(row.get("last_time_ms"));
        Long eventTime = asLong(row.get("event_time_ms"));
        Long ingestTime = asLong(row.get("ingest_time_ms"));
        out.put("first_time", FeatureJson.iso(firstTime));
        out.put("last_time", FeatureJson.iso(lastTime));
        out.put("event_time", FeatureJson.iso(eventTime));
        out.put("ingest_time", FeatureJson.iso(ingestTime));
        out.put("created_at", FeatureJson.iso(ingestTime));
        if (includeRaw) {
            out.put("raw", row.get("raw_json") == null ? new LinkedHashMap<>() : FeatureJson.map(String.valueOf(row.get("raw_json"))));
        }
        return out;
    }

    public static Long parseTime(Object value) {
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        try {
            return FeatureJson.epochMillis(value);
        } catch (FeatureException ex) {
            throw FeatureException.badRequest(ex.getMessage());
        }
    }

    public static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    public static int pageParam(Object value, int fallback) {
        int parsed = FeatureJson.integer(value, fallback);
        return Math.max(1, parsed);
    }

    public static int pageSizeParam(Object value, int fallback, int max) {
        int parsed = FeatureJson.integer(value, fallback);
        return Math.min(max, Math.max(1, parsed));
    }
}
