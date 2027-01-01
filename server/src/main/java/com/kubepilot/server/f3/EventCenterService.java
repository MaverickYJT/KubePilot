package com.kubepilot.server.f3;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.kubepilot.server.client.CollectorClient;
import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.observability.FeatureAudit;
import com.kubepilot.server.observability.FeatureJson;
import com.kubepilot.server.observability.ObservabilityProperties;

@Service
public class EventCenterService {
    private static final Logger log = LoggerFactory.getLogger(EventCenterService.class);
    private static final String EVENTS_PATH = "/internal/v1/observability/events";
    private static final int REGEX_CANDIDATE_LIMIT = 50_000;
    private static final String[] CSV_HEADERS = {
            "event_uid", "namespace", "type", "category", "reason", "involved_kind", "involved_name",
            "pod_name", "workload_kind", "workload_name", "node_name", "message", "count",
            "first_time", "last_time", "source_component"
    };
    private static final DateTimeFormatter EXPORT_TS = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
            .withZone(ZoneOffset.UTC);

    public record ExportPayload(byte[] bytes, String contentType, String filename, long count) {
    }

    private final JdbcTemplate jdbc;
    private final CollectorClient collectorClient;
    private final ObservabilityProperties properties;
    private final FeatureAudit audit;
    private final AtomicBoolean syncing = new AtomicBoolean(false);
    private final AtomicBoolean cleaning = new AtomicBoolean(false);

    public EventCenterService(JdbcTemplate jdbc, CollectorClient collectorClient,
                              ObservabilityProperties properties, FeatureAudit audit) {
        this.jdbc = jdbc;
        this.collectorClient = collectorClient;
        this.properties = properties;
        this.audit = audit;
    }

    public static String categorize(Map<String, Object> item) {
        return EventSupport.categorize(item);
    }

    public void seedRetention() {
        long now = System.currentTimeMillis();
        List<String> keys = new ArrayList<>(EventSupport.CATEGORIES);
        keys.add("default");
        for (String category : keys) {
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM k8s_event_retention WHERE category = ?", Integer.class, category);
            if (count != null && count == 0) {
                try {
                    jdbc.update("INSERT INTO k8s_event_retention "
                                    + "(category, retention_days, enabled, last_deleted_count, updated_at_ms) VALUES (?,?,TRUE,0,?)",
                            category, properties.getRetentionDays(), now);
                } catch (DuplicateKeyException ignored) {
                    // Another instance seeded concurrently.
                }
            }
        }
    }

    public void ensureCheckpoint() {
        long now = System.currentTimeMillis();
        int updated = jdbc.update("UPDATE k8s_event_checkpoints SET updated_at_ms = updated_at_ms WHERE id = 1");
        if (updated == 0) {
            try {
                jdbc.update("INSERT INTO k8s_event_checkpoints "
                        + "(id, cursor, resource_version, watch_connected, last_error, resync_count, updated_at_ms) "
                        + "VALUES (1,'','',FALSE,'',0,?)", now);
            } catch (DuplicateKeyException ignored) {
                // Concurrent initializer already inserted id=1.
            }
        }
    }

    public Map<String, Object> categories() {
        seedRetentionIfMissing();
        List<Map<String, Object>> rows = EventSupport.rows(jdbc,
                "SELECT * FROM k8s_event_retention");
        Map<String, Map<String, Object>> byCategory = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            byCategory.put(String.valueOf(row.get("category")), row);
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (String category : EventSupport.CATEGORIES) {
            Map<String, Object> row = byCategory.get(category);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("category", category);
            item.put("label", EventSupport.CATEGORY_LABELS.get(category));
            item.put("retention_days", row == null ? properties.getRetentionDays() : row.get("retention_days"));
            item.put("enabled", row == null || FeatureJson.bool(row.get("enabled"), true));
            items.add(item);
        }
        Map<String, Object> defaultRow = byCategory.get("default");
        int defaultDays = defaultRow == null ? properties.getRetentionDays()
                : FeatureJson.integer(defaultRow.get("retention_days"), properties.getRetentionDays());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("default_retention_days", defaultDays);
        return result;
    }

    public Map<String, Object> retentionDetail() {
        seedRetentionIfMissing();
        Map<String, Object> base = categories();
        List<Map<String, Object>> rows = EventSupport.rows(jdbc,
                "SELECT * FROM k8s_event_retention ORDER BY category ASC");
        Map<String, Map<String, Object>> byCategory = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            byCategory.put(String.valueOf(row.get("category")), row);
        }
        List<Map<String, Object>> items = new ArrayList<>();
        Long globalLastCleanup = null;
        for (Object obj : (List<?>) base.get("items")) {
            Map<String, Object> item = new LinkedHashMap<>(FeatureJson.asMap(obj));
            Map<String, Object> row = byCategory.get(String.valueOf(item.get("category")));
            Long lastCleanup = row == null ? null : EventSupport.asLong(row.get("last_cleanup_at_ms"));
            item.put("last_cleanup_at", FeatureJson.iso(lastCleanup));
            item.put("last_cleanup_at_ms", lastCleanup);
            item.put("last_deleted_count", row == null ? 0 : row.get("last_deleted_count"));
            items.add(item);
            if (lastCleanup != null && (globalLastCleanup == null || lastCleanup > globalLastCleanup)) {
                globalLastCleanup = lastCleanup;
            }
        }
        Map<String, Object> defaultRow = byCategory.get("default");
        if (defaultRow != null && EventSupport.asLong(defaultRow.get("last_cleanup_at_ms")) != null) {
            Long defLast = EventSupport.asLong(defaultRow.get("last_cleanup_at_ms"));
            globalLastCleanup = globalLastCleanup == null ? defLast : Math.max(globalLastCleanup, defLast);
        }
        long lastDeleted = defaultRow == null ? 0L : FeatureJson.longValue(defaultRow.get("last_deleted_count"), 0L);
        Map<String, Object> result = new LinkedHashMap<>(base);
        result.put("items", items);
        result.put("last_cleanup_at", FeatureJson.iso(globalLastCleanup));
        result.put("last_cleanup_at_ms", globalLastCleanup);
        result.put("last_deleted_count", lastDeleted);
        return result;
    }

    private void seedRetentionIfMissing() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM k8s_event_retention", Integer.class);
        if (count == null || count < EventSupport.CATEGORIES.size() + 1) {
            seedRetention();
        }
    }

    public Map<String, Object> updateRetention(Map<String, Object> body) {
        if (body == null) {
            throw FeatureException.badRequest("Request body is required");
        }
        seedRetentionIfMissing();
        List<Object> itemsRaw = FeatureJson.asList(body.get("items"));
        long now = System.currentTimeMillis();
        if (!itemsRaw.isEmpty()) {
            String topCategory = FeatureJson.string(body.get("category"), "").trim();
            if (body.get("retention_days") != null) {
                applyRetentionEntry(topCategory.isEmpty() ? "default" : topCategory, body, now);
            } else if (body.get("default_retention_days") != null) {
                Map<String, Object> defaults = new LinkedHashMap<>();
                defaults.put("retention_days", body.get("default_retention_days"));
                if (body.get("enabled") != null) {
                    defaults.put("enabled", body.get("enabled"));
                }
                applyRetentionEntry("default", defaults, now);
            }
            for (Object obj : itemsRaw) {
                Map<String, Object> entry = FeatureJson.asMap(obj);
                String category = FeatureJson.string(entry.get("category"), "").trim();
                if (category.isEmpty()) {
                    throw FeatureException.badRequest("category is required in retention items");
                }
                applyRetentionEntry(category, entry, now);
            }
            audit.success("UPDATE", "k8s_event_retention", "batch", null, body, Map.of("updated", true));
        } else {
            String category = FeatureJson.string(body.get("category"), "").trim();
            applyRetentionEntry(category.isEmpty() ? "default" : category, body, now);
            audit.success("UPDATE", "k8s_event_retention",
                    category.isEmpty() || category.equalsIgnoreCase("default") ? "default" : category,
                    null, body, Map.of("updated", true));
        }
        return retentionDetail();
    }

    private void applyRetentionEntry(String category, Map<String, Object> entry, long now) {
        boolean isDefault = category.isBlank() || category.equalsIgnoreCase("default");
        if (!isDefault && !EventSupport.CATEGORIES.contains(category)) {
            throw FeatureException.badRequest("Unsupported category: " + category);
        }
        if (!entry.containsKey("retention_days") || entry.get("retention_days") == null) {
            throw FeatureException.badRequest("retention_days is required");
        }
        int days = FeatureJson.integer(entry.get("retention_days"), -1);
        if (days < 1 || days > 3650) {
            throw FeatureException.badRequest("retention_days must be between 1 and 3650");
        }
        Boolean enabled = entry.containsKey("enabled") && entry.get("enabled") != null
                ? FeatureJson.bool(entry.get("enabled"), true) : null;
        if (isDefault) {
            if (enabled != null) {
                jdbc.update("UPDATE k8s_event_retention SET retention_days = ?, enabled = ?, updated_at_ms = ? WHERE category = 'default'",
                        days, enabled, now);
                jdbc.update("UPDATE k8s_event_retention SET retention_days = ?, enabled = ?, updated_at_ms = ? WHERE category <> 'default'",
                        days, enabled, now);
            } else {
                jdbc.update("UPDATE k8s_event_retention SET retention_days = ?, updated_at_ms = ? WHERE category = 'default'",
                        days, now);
                jdbc.update("UPDATE k8s_event_retention SET retention_days = ?, updated_at_ms = ? WHERE category <> 'default'",
                        days, now);
            }
        } else if (enabled != null) {
            jdbc.update("UPDATE k8s_event_retention SET retention_days = ?, enabled = ?, updated_at_ms = ? WHERE category = ?",
                    days, enabled, now, category);
        } else {
            jdbc.update("UPDATE k8s_event_retention SET retention_days = ?, updated_at_ms = ? WHERE category = ?",
                    days, now, category);
        }
    }

    public Map<String, Object> cleanupManual() {
        Map<String, Object> result = cleanupInternal();
        audit.success("CLEANUP", "k8s_event_retention", "all", null, Map.of("manual", true), result);
        return result;
    }

    @Scheduled(fixedDelayString = "${kubepilot.observability.event-retention-cleanup-interval-ms:3600000}")
    public void cleanupScheduled() {
        if (!properties.isEventSyncEnabled()) {
            return;
        }
        try {
            cleanupInternal();
        } catch (Exception ex) {
            log.warn("Scheduled k8s event retention cleanup failed: {}", ex.getMessage());
        } finally {
            cleaning.set(false);
        }
    }

    private Map<String, Object> cleanupInternal() {
        if (!cleaning.compareAndSet(false, true)) {
            throw new FeatureException(409, "cleanup_in_progress", "Event retention cleanup is already running");
        }
        long startNanos = System.nanoTime();
        long now = System.currentTimeMillis();
        try {
            seedRetentionIfMissing();
            List<Map<String, Object>> rows = EventSupport.rows(jdbc,
                    "SELECT * FROM k8s_event_retention WHERE category <> 'default'");
            Map<String, Integer> retentionMap = new LinkedHashMap<>();
            Map<String, Boolean> enabledMap = new LinkedHashMap<>();
            for (Map<String, Object> row : rows) {
                retentionMap.put(String.valueOf(row.get("category")),
                        FeatureJson.integer(row.get("retention_days"), properties.getRetentionDays()));
                enabledMap.put(String.valueOf(row.get("category")), FeatureJson.bool(row.get("enabled"), true));
            }
            Map<String, Long> byCategory = new LinkedHashMap<>();
            long deletedTotal = 0;
            for (String category : EventSupport.CATEGORIES) {
                long deletedForCategory = 0;
                int days = retentionMap.getOrDefault(category, properties.getRetentionDays());
                boolean enabled = enabledMap.getOrDefault(category, true);
                if (enabled && days > 0) {
                    long cutoff = now - days * 86_400_000L;
                    while (true) {
                        int batch = jdbc.update("DELETE FROM k8s_events WHERE id IN ("
                                + "SELECT id FROM k8s_events WHERE category = ? AND COALESCE(last_time_ms, ingest_time_ms) < ? LIMIT 5000)",
                                category, cutoff);
                        deletedForCategory += batch;
                        if (batch < 5000) {
                            break;
                        }
                    }
                }
                byCategory.put(category, deletedForCategory);
                deletedTotal += deletedForCategory;
                jdbc.update("UPDATE k8s_event_retention SET last_cleanup_at_ms = ?, last_deleted_count = ?, updated_at_ms = ? WHERE category = ?",
                        now, (int) Math.min(Integer.MAX_VALUE, deletedForCategory), now, category);
            }
            jdbc.update("UPDATE k8s_event_retention SET last_cleanup_at_ms = ?, last_deleted_count = ?, updated_at_ms = ? WHERE category = 'default'",
                    now, (int) Math.min(Integer.MAX_VALUE, deletedTotal), now);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("deleted_total", deletedTotal);
            result.put("by_category", byCategory);
            result.put("duration_ms", (System.nanoTime() - startNanos) / 1_000_000L);
            return result;
        } finally {
            cleaning.set(false);
        }
    }

    public int ingestBatch(List<Map<String, Object>> items) {
        if (items == null || items.isEmpty()) {
            return 0;
        }
        int processed = 0;
        long now = System.currentTimeMillis();
        for (Map<String, Object> item : items) {
            if (item == null || item.isEmpty()) {
                continue;
            }
            String changeType = FeatureJson.string(item.get("change_type"), "");
            if ("DELETED".equalsIgnoreCase(changeType)) {
                continue;
            }
            String eventUid = FeatureJson.string(item.get("event_uid"), "").trim();
            if (eventUid.isEmpty()) {
                eventUid = FeatureJson.string(item.get("uid"), "").trim();
            }
            if (eventUid.isEmpty()) {
                eventUid = FeatureJson.digest(item);
            }
            String namespace = FeatureJson.string(item.get("namespace"), "");
            String type = FeatureJson.string(item.get("type"), "");
            String reason = FeatureJson.string(item.get("reason"), "");
            String message = FeatureJson.string(item.get("message"), "");
            String category = EventSupport.categorize(item);
            String involvedKind = FeatureJson.string(item.get("involved_kind"), "");
            String involvedName = FeatureJson.string(item.get("involved_name"), "");
            String involvedUid = FeatureJson.string(item.get("involved_uid"), "");
            String podName = FeatureJson.string(item.get("pod_name"), "");
            if (podName.isEmpty() && "Pod".equalsIgnoreCase(involvedKind)) {
                podName = involvedName;
            }
            String workloadKind = FeatureJson.string(item.get("workload_kind"), "");
            String workloadName = FeatureJson.string(item.get("workload_name"), "");
            String nodeName = FeatureJson.string(item.get("node_name"), "");
            String action = FeatureJson.string(item.get("action"), "");
            String sourceComponent = FeatureJson.string(item.get("source_component"), "");
            String reportingInstance = FeatureJson.string(item.get("reporting_instance"), "");
            long count = Math.max(1L, FeatureJson.longValue(item.get("count"), 1L));
            Long lastTime = EventSupport.positiveTime(item, "last_time_ms", "last_time");
            Long eventTime = EventSupport.positiveTime(item, "event_time_ms", "event_time");
            Long firstTime = EventSupport.positiveTime(item, "first_time_ms", "first_time");
            if (lastTime == null) {
                lastTime = eventTime != null ? eventTime : (firstTime != null ? firstTime : now);
            }
            if (firstTime == null) {
                firstTime = lastTime;
            }
            String resourceVersion = FeatureJson.string(item.get("resource_version"), "");
            Map<String, Object> labels = item.get("labels") != null
                    ? FeatureJson.asMap(item.get("labels")) : FeatureJson.map(FeatureJson.string(item.get("labels_json"), "{}"));
            String labelsJson = FeatureJson.json(labels);
            String rawJson = FeatureJson.json(item);
            String clusterId = FeatureJson.string(item.get("cluster_id"), "").trim();
            if (clusterId.isEmpty()) {
                clusterId = properties.getClusterId() == null || properties.getClusterId().isBlank()
                        ? "default" : properties.getClusterId();
            }

            Object[] mutableArgs = {
                    clusterId, namespace, type, reason, category, message, involvedKind, involvedName, involvedUid,
                    podName, workloadKind, workloadName, nodeName, action, sourceComponent, reportingInstance,
                    count, firstTime, lastTime, eventTime, resourceVersion, labelsJson, rawJson
            };
            int updated = updateByUid(eventUid, mutableArgs);
            if (updated == 0) {
                Object[] insertArgs = {
                        eventUid, clusterId, namespace, type, reason, category, message, involvedKind, involvedName,
                        involvedUid, podName, workloadKind, workloadName, nodeName, action, sourceComponent,
                        reportingInstance, count, firstTime, lastTime, eventTime, now, resourceVersion, labelsJson, rawJson
                };
                try {
                    jdbc.update("INSERT INTO k8s_events (event_uid, cluster_id, namespace, type, reason, category, message, "
                                    + "involved_kind, involved_name, involved_uid, pod_name, workload_kind, workload_name, node_name, "
                                    + "action, source_component, reporting_instance, count, first_time_ms, last_time_ms, event_time_ms, "
                                    + "ingest_time_ms, resource_version, labels_json, raw_json) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                            insertArgs);
                } catch (DuplicateKeyException ex) {
                    updateByUid(eventUid, mutableArgs);
                }
            }
            processed++;
        }
        return processed;
    }

    private int updateByUid(String eventUid, Object[] mutableArgs) {
        Object[] args = new Object[mutableArgs.length + 1];
        System.arraycopy(mutableArgs, 0, args, 0, mutableArgs.length);
        args[mutableArgs.length] = eventUid;
        return jdbc.update("UPDATE k8s_events SET cluster_id=?, namespace=?, type=?, reason=?, category=?, message=?, "
                        + "involved_kind=?, involved_name=?, involved_uid=?, pod_name=?, workload_kind=?, workload_name=?, node_name=?, "
                        + "action=?, source_component=?, reporting_instance=?, count=?, first_time_ms=?, last_time_ms=?, event_time_ms=?, "
                        + "resource_version=?, labels_json=?, raw_json=? WHERE event_uid=?", args);
    }

    public Map<String, Object> listEvents(Map<String, ?> query) {
        long now = System.currentTimeMillis();
        EventSupport.EventWhere where = EventSupport.buildEventWhere(query, false, now);
        int page = EventSupport.pageParam(query.get("page"), 1);
        int pageSize = EventSupport.pageSizeParam(query.get("page_size"), 20, 200);
        long total;
        List<Map<String, Object>> rows;
        if (where.hasRegex()) {
            List<Map<String, Object>> candidates = EventSupport.rows(jdbc,
                    "SELECT * FROM k8s_events" + where.sql()
                            + " ORDER BY last_time_ms DESC, id DESC LIMIT " + REGEX_CANDIDATE_LIMIT, where.args().toArray());
            List<Map<String, Object>> matched = new ArrayList<>();
            for (Map<String, Object> row : candidates) {
                if (EventSupport.matchesEventRegex(row, where.reasonPattern(), where.messagePattern())) {
                    matched.add(row);
                }
            }
            total = matched.size();
            int from = (int) Math.min((long) matched.size(), (long) (page - 1) * pageSize);
            int to = Math.min(matched.size(), from + pageSize);
            rows = new ArrayList<>(matched.subList(from, to));
        } else {
            Long count = jdbc.queryForObject("SELECT COUNT(*) FROM k8s_events" + where.sql(), Long.class, where.args().toArray());
            total = count == null ? 0L : count;
            List<Object> args = new ArrayList<>(where.args());
            args.add(pageSize);
            args.add((long) (page - 1) * pageSize);
            rows = EventSupport.rows(jdbc, "SELECT * FROM k8s_events" + where.sql()
                    + " ORDER BY last_time_ms DESC, id DESC LIMIT ? OFFSET ?", args.toArray());
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            items.add(EventSupport.formatEvent(row, false));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("total", total);
        result.put("page", page);
        result.put("page_size", pageSize);
        return result;
    }

    public Map<String, Object> getEvent(long id) {
        Map<String, Object> row = EventSupport.rowOrNull(jdbc, "SELECT * FROM k8s_events WHERE id = ?", id);
        if (row == null) {
            throw FeatureException.notFound("Event not found: " + id);
        }
        return EventSupport.formatEvent(row, true);
    }

    public Map<String, Object> summary(Map<String, ?> query) {
        long now = System.currentTimeMillis();
        EventSupport.EventWhere where = EventSupport.buildEventWhere(query, true, now);
        int bucketSeconds = FeatureJson.integer(query.get("bucket_seconds"), 3600);
        bucketSeconds = Math.min(86_400, Math.max(60, bucketSeconds));
        long bucketMs = bucketSeconds * 1000L;

        Map<String, Object> result = new LinkedHashMap<>();
        long total;
        long warningCount;
        long normalCount;
        List<Map<String, Object>> byType = new ArrayList<>();
        List<Map<String, Object>> byReason = new ArrayList<>();
        List<Map<String, Object>> byCategory = new ArrayList<>();
        List<Map<String, Object>> byNamespace = new ArrayList<>();
        List<Map<String, Object>> byWorkload = new ArrayList<>();
        List<Map<String, Object>> byNode = new ArrayList<>();
        List<Map<String, Object>> trend = new ArrayList<>();

        if (where.hasRegex()) {
            List<Map<String, Object>> candidates = EventSupport.rows(jdbc,
                    "SELECT * FROM k8s_events" + where.sql() + " LIMIT " + REGEX_CANDIDATE_LIMIT, where.args().toArray());
            List<Map<String, Object>> matched = new ArrayList<>();
            for (Map<String, Object> row : candidates) {
                if (EventSupport.matchesEventRegex(row, where.reasonPattern(), where.messagePattern())) {
                    matched.add(row);
                }
            }
            total = matched.size();
            warningCount = matched.stream().filter(r -> "warning".equalsIgnoreCase(String.valueOf(r.get("type")))).count();
            normalCount = matched.stream().filter(r -> "normal".equalsIgnoreCase(String.valueOf(r.get("type")))).count();
            byType = topCounts(matched, "type");
            byReason = topCounts(matched, "reason");
            byCategory = topCounts(matched, "category");
            byNamespace = topCounts(matched, "namespace");
            byWorkload = topCounts(matched, "workload_name");
            byNode = topCounts(matched, "node_name");
            Map<Long, long[]> buckets = new java.util.TreeMap<>();
            for (Map<String, Object> row : matched) {
                Long t = EventSupport.asLong(row.get("last_time_ms"));
                if (t == null) {
                    t = EventSupport.asLong(row.get("ingest_time_ms"));
                }
                if (t == null) {
                    continue;
                }
                long b = t - Math.floorMod(t, bucketMs);
                long[] acc = buckets.computeIfAbsent(b, k -> new long[3]);
                acc[0]++;
                if ("warning".equalsIgnoreCase(String.valueOf(row.get("type")))) {
                    acc[1]++;
                } else if ("normal".equalsIgnoreCase(String.valueOf(row.get("type")))) {
                    acc[2]++;
                }
            }
            for (Map.Entry<Long, long[]> entry : buckets.entrySet()) {
                trend.add(trendItem(entry.getKey(), entry.getValue()[0], entry.getValue()[1], entry.getValue()[2]));
            }
        } else {
            Map<String, Object> agg = EventSupport.rowOrNull(jdbc,
                    "SELECT COUNT(*) AS total, "
                            + "COALESCE(SUM(CASE WHEN LOWER(type) = 'warning' THEN 1 ELSE 0 END), 0) AS warning_count, "
                            + "COALESCE(SUM(CASE WHEN LOWER(type) = 'normal' THEN 1 ELSE 0 END), 0) AS normal_count "
                            + "FROM k8s_events" + where.sql(), where.args().toArray());
            total = agg == null ? 0L : FeatureJson.longValue(agg.get("total"), 0L);
            warningCount = agg == null ? 0L : FeatureJson.longValue(agg.get("warning_count"), 0L);
            normalCount = agg == null ? 0L : FeatureJson.longValue(agg.get("normal_count"), 0L);
            byType = sqlTopCounts("type", where);
            byReason = sqlTopCounts("reason", where);
            byCategory = sqlTopCounts("category", where);
            byNamespace = sqlTopCounts("namespace", where);
            byWorkload = sqlTopCounts("workload_name", where);
            byNode = sqlTopCounts("node_name", where);

            List<Object> trendArgs = new ArrayList<>();
            trendArgs.add(bucketMs);
            trendArgs.addAll(where.args());
            List<Map<String, Object>> trendRows = EventSupport.rows(jdbc,
                    "SELECT (COALESCE(last_time_ms, ingest_time_ms) - MOD(COALESCE(last_time_ms, ingest_time_ms), ?)) AS bucket_ms, "
                            + "COUNT(*) AS cnt, COALESCE(SUM(CASE WHEN LOWER(type) = 'warning' THEN 1 ELSE 0 END), 0) AS warn, "
                            + "COALESCE(SUM(CASE WHEN LOWER(type) = 'normal' THEN 1 ELSE 0 END), 0) AS norm "
                            + "FROM k8s_events" + where.sql()
                            + " GROUP BY bucket_ms ORDER BY bucket_ms ASC", trendArgs.toArray());
            for (Map<String, Object> row : trendRows) {
                trend.add(trendItem(EventSupport.asLong(row.get("bucket_ms")),
                        FeatureJson.longValue(row.get("cnt"), 0L),
                        FeatureJson.longValue(row.get("warn"), 0L),
                        FeatureJson.longValue(row.get("norm"), 0L)));
            }
        }

        result.put("total", total);
        result.put("warning_count", warningCount);
        result.put("normal_count", normalCount);
        result.put("by_type", byType);
        result.put("by_reason", byReason);
        result.put("by_category", byCategory);
        result.put("by_namespace", byNamespace);
        result.put("by_workload", byWorkload);
        result.put("by_node", byNode);
        result.put("trend", trend);
        return result;
    }

    private List<Map<String, Object>> sqlTopCounts(String column, EventSupport.EventWhere where) {
        List<Map<String, Object>> rows = EventSupport.rows(jdbc,
                "SELECT " + column + " AS name, COUNT(*) AS \"value\" FROM k8s_events" + where.sql()
                        + " GROUP BY " + column + " ORDER BY COUNT(*) DESC, name ASC LIMIT 10", where.args().toArray());
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            Object name = row.get("name");
            item.put("name", name == null ? "" : String.valueOf(name));
            item.put("value", FeatureJson.longValue(row.get("value"), 0L));
            out.add(item);
        }
        return out;
    }

    private List<Map<String, Object>> topCounts(List<Map<String, Object>> rows, String field) {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String key = row.get(field) == null ? "" : String.valueOf(row.get(field));
            counts.merge(key, 1L, Long::sum);
        }
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed()
                        .thenComparing(Map.Entry.comparingByKey()))
                .limit(10)
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("name", e.getKey());
                    m.put("value", e.getValue());
                    return m;
                })
                .collect(java.util.stream.Collectors.toList());
    }

    private Map<String, Object> trendItem(Long bucketMs, long count, long warning, long normal) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("bucket_start_ms", bucketMs);
        item.put("bucket_start", FeatureJson.iso(bucketMs));
        item.put("count", count);
        item.put("warning_count", warning);
        item.put("normal_count", normal);
        return item;
    }

    public ExportPayload export(Map<String, ?> query) {
        String format = FeatureJson.string(query.get("format"), "csv").trim().toLowerCase(Locale.ROOT);
        if (!format.equals("csv") && !format.equals("json")) {
            throw FeatureException.badRequest("format must be csv or json");
        }
        long maxRows = Math.min(10_000L, Math.max(1L, properties.getMaxExportRows()));
        long now = System.currentTimeMillis();
        EventSupport.EventWhere where = EventSupport.buildEventWhere(query, false, now);
        List<Map<String, Object>> rows;
        if (where.hasRegex()) {
            List<Map<String, Object>> candidates = EventSupport.rows(jdbc,
                    "SELECT * FROM k8s_events" + where.sql()
                            + " ORDER BY last_time_ms DESC, id DESC LIMIT " + REGEX_CANDIDATE_LIMIT, where.args().toArray());
            rows = new ArrayList<>();
            for (Map<String, Object> row : candidates) {
                if (EventSupport.matchesEventRegex(row, where.reasonPattern(), where.messagePattern())) {
                    rows.add(row);
                    if (rows.size() > maxRows) {
                        throw exportLimitExceeded(maxRows);
                    }
                }
            }
        } else {
            Long total = jdbc.queryForObject("SELECT COUNT(*) FROM k8s_events" + where.sql(), Long.class, where.args().toArray());
            long count = total == null ? 0L : total;
            if (count > maxRows) {
                throw exportLimitExceeded(maxRows);
            }
            rows = EventSupport.rows(jdbc, "SELECT * FROM k8s_events" + where.sql()
                    + " ORDER BY last_time_ms DESC, id DESC", where.args().toArray());
            if (rows.size() > maxRows) {
                throw exportLimitExceeded(maxRows);
            }
        }

        String filename = "k8s-events-" + EXPORT_TS.format(Instant.now()) + "." + format;
        byte[] bytes;
        String contentType;
        if (format.equals("csv")) {
            bytes = buildCsv(rows);
            contentType = "text/csv;charset=UTF-8";
        } else {
            List<Map<String, Object>> items = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                items.add(EventSupport.formatEvent(row, false));
            }
            bytes = FeatureJson.json(items).getBytes(StandardCharsets.UTF_8);
            contentType = "application/json";
        }

        Map<String, Object> auditRequest = new LinkedHashMap<>();
        for (Map.Entry<String, ?> entry : query.entrySet()) {
            if (!entry.getKey().equals("format")) {
                auditRequest.put(entry.getKey(), entry.getValue());
            }
        }
        auditRequest.put("format", format);
        Map<String, Object> auditResult = new LinkedHashMap<>();
        auditResult.put("count", rows.size());
        auditResult.put("filename", filename);
        auditResult.put("format", format);
        audit.success("EXPORT", "k8s_event", "export", null, auditRequest, auditResult);
        return new ExportPayload(bytes, contentType, filename, rows.size());
    }

    private FeatureException exportLimitExceeded(long maxRows) {
        return new FeatureException(422, "export_limit_exceeded",
                "导出超过 " + maxRows + " 条上限，请缩小时间范围或增加过滤条件");
    }

    private byte[] buildCsv(List<Map<String, Object>> rows) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.join(",", CSV_HEADERS)).append("\r\n");
        for (Map<String, Object> row : rows) {
            Map<String, Object> formatted = EventSupport.formatEvent(row, false);
            for (int i = 0; i < CSV_HEADERS.length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(csvCell(formatted.get(CSV_HEADERS[i])));
            }
            sb.append("\r\n");
        }
        byte[] content = sb.toString().getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[3 + content.length];
        out[0] = (byte) 0xEF;
        out[1] = (byte) 0xBB;
        out[2] = (byte) 0xBF;
        System.arraycopy(content, 0, out, 3, content.length);
        return out;
    }

    public static String csvCell(Object value) {
        String s = value == null ? "" : String.valueOf(value);
        s = s.replace('\r', ' ').replace('\n', ' ');
        if (!s.isEmpty() && (s.charAt(0) == '=' || s.charAt(0) == '+' || s.charAt(0) == '-' || s.charAt(0) == '@')) {
            s = "'" + s;
        }
        String escaped = s.replace("\"", "\"\"");
        boolean needsQuotes = escaped.indexOf('"') >= 0 || escaped.indexOf(',') >= 0 || escaped.indexOf(' ') >= 0;
        return needsQuotes ? "\"" + escaped + "\"" : escaped;
    }

    public Map<String, Object> syncManual() {
        return doSync(false);
    }

    public Map<String, Object> resyncManual() {
        ensureCheckpoint();
        jdbc.update("UPDATE k8s_event_checkpoints SET resync_count = resync_count + 1, updated_at_ms = ? WHERE id = 1",
                System.currentTimeMillis());
        Map<String, Object> status = doSync(true);
        Map<String, Object> resultSummary = new LinkedHashMap<>();
        resultSummary.put("synced_count", status.get("synced_count"));
        resultSummary.put("cursor", status.get("checkpoint") instanceof Map<?, ?> cp
                ? FeatureJson.asMap(cp).get("cursor") : null);
        resultSummary.put("sync_error", status.get("sync_error"));
        audit.success("RESYNC", "k8s_event", "collector", null, Map.of("reset", true), resultSummary);
        return status;
    }

    @Scheduled(fixedDelayString = "${kubepilot.observability.event-sync-interval-ms:1000}")
    public void syncScheduled() {
        if (!properties.isEventSyncEnabled()) {
            return;
        }
        try {
            doSync(false);
        } catch (Exception ex) {
            log.warn("Scheduled k8s event sync failed: {}", ex.getMessage());
        }
    }

    public Map<String, Object> doSync(boolean forceReset) {
        if (!syncing.compareAndSet(false, true)) {
            Map<String, Object> status = collectorStatus(false, null, null);
            status.put("synced_count", 0);
            status.put("skipped", true);
            return status;
        }
        ensureCheckpoint();
        Map<String, Object> checkpoint = EventSupport.rowOrNull(jdbc,
                "SELECT * FROM k8s_event_checkpoints WHERE id = 1");
        String cursor = checkpoint == null ? "" : FeatureJson.string(checkpoint.get("cursor"), "");
        boolean needReset = forceReset || cursor == null || cursor.isBlank();
        String currentCursor = cursor == null ? "" : cursor;
        String nextCursor = currentCursor;
        int processed = 0;
        int pages = 0;
        boolean resetRetried = false;
        String syncError = null;
        Map<String, Object> goStatus = new LinkedHashMap<>();
        boolean lastWatchConnected = checkpoint != null && FeatureJson.bool(checkpoint.get("watch_connected"), false);
        String resourceVersion = checkpoint == null ? "" : FeatureJson.string(checkpoint.get("resource_version"), "");

        try {
            while (true) {
                Map<String, String> query = new LinkedHashMap<>();
                if (pages == 0 && needReset) {
                    query.put("reset", "true");
                    query.put("limit", "1000");
                } else {
                    query.put("cursor", currentCursor);
                    query.put("limit", "500");
                }
                JsonNode response = collectorClient.get(EVENTS_PATH, query);
                if (response == null || response.isNull()) {
                    throw new IllegalStateException("Collector returned an empty response");
                }
                if (pages == 0 && !needReset && !resetRetried) {
                    String latestCursor = response.path("status").path("latest_cursor").asText("");
                    Long currentNum = parseCursor(currentCursor);
                    Long latestNum = parseCursor(latestCursor);
                    if (currentNum != null && latestNum != null && currentNum > latestNum) {
                        log.info("Collector cursor {} is ahead of buffer latest {}, resetting event ingestion",
                                currentCursor, latestCursor);
                        needReset = true;
                        resetRetried = true;
                        continue;
                    }
                }
                List<Map<String, Object>> items = new ArrayList<>();
                for (JsonNode node : response.path("items")) {
                    items.add(FeatureJson.asMap(node));
                }
                processed += ingestBatch(items);
                JsonNode nextNode = response.get("next_cursor");
                if (nextNode != null && !nextNode.isNull()) {
                    nextCursor = nextNode.asText();
                }
                currentCursor = nextCursor;
                JsonNode statusNode = response.get("status");
                if (statusNode != null && statusNode.isObject()) {
                    goStatus = FeatureJson.asMap(statusNode);
                    if (goStatus.get("resource_version") != null) {
                        resourceVersion = String.valueOf(goStatus.get("resource_version"));
                    }
                    lastWatchConnected = FeatureJson.bool(goStatus.get("watch_connected"), lastWatchConnected);
                }
                long now = System.currentTimeMillis();
                jdbc.update("UPDATE k8s_event_checkpoints SET cursor = ?, resource_version = ?, watch_connected = ?, updated_at_ms = ? WHERE id = 1",
                        nextCursor, resourceVersion, lastWatchConnected, now);
                pages++;
                boolean hasMore = response.path("has_more").asBoolean(false);
                if (!hasMore || pages >= 20) {
                    break;
                }
            }
            Long maxEventTime = jdbc.queryForObject("SELECT MAX(last_time_ms) FROM k8s_events", Long.class);
            long now = System.currentTimeMillis();
            jdbc.update("UPDATE k8s_event_checkpoints SET cursor = ?, resource_version = ?, watch_connected = ?, "
                            + "last_sync_at_ms = ?, last_event_time_ms = COALESCE(?, last_event_time_ms), last_error = '', updated_at_ms = ? WHERE id = 1",
                    nextCursor, resourceVersion, lastWatchConnected, now, maxEventTime, now);
        } catch (Exception ex) {
            String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            syncError = message;
            long now = System.currentTimeMillis();
            jdbc.update("UPDATE k8s_event_checkpoints SET last_error = ?, last_sync_at_ms = ?, watch_connected = FALSE, updated_at_ms = ? WHERE id = 1",
                    EventSupport.truncate(message, 2000), now, now);
        } finally {
            syncing.set(false);
        }
        Map<String, Object> status = collectorStatus(false, goStatus, syncError);
        status.put("synced_count", processed);
        status.put("pages", pages);
        if (syncError != null) {
            status.put("sync_error", syncError);
        }
        return status;
    }

    public Map<String, Object> collectorStatus() {
        return collectorStatus(true, null, null);
    }

    private Map<String, Object> collectorStatus(boolean fetchRemote, Map<String, Object> knownGoStatus, String syncError) {
        ensureCheckpoint();
        Map<String, Object> cp = EventSupport.rowOrNull(jdbc, "SELECT * FROM k8s_event_checkpoints WHERE id = 1");
        if (cp == null) {
            cp = new LinkedHashMap<>();
        }
        Long lastSyncMs = EventSupport.asLong(cp.get("last_sync_at_ms"));
        Long lastEventMs = EventSupport.asLong(cp.get("last_event_time_ms"));

        Map<String, Object> checkpointJson = new LinkedHashMap<>();
        checkpointJson.put("cursor", FeatureJson.string(cp.get("cursor"), ""));
        checkpointJson.put("resource_version", FeatureJson.string(cp.get("resource_version"), ""));
        checkpointJson.put("watch_connected", FeatureJson.bool(cp.get("watch_connected"), false));
        checkpointJson.put("last_sync_at", FeatureJson.iso(lastSyncMs));
        checkpointJson.put("last_event_time", FeatureJson.iso(lastEventMs));
        checkpointJson.put("last_error", FeatureJson.string(cp.get("last_error"), ""));
        checkpointJson.put("resync_count", FeatureJson.integer(cp.get("resync_count"), 0));

        Map<String, Object> collector = new LinkedHashMap<>();
        if (knownGoStatus != null) {
            collector.putAll(knownGoStatus);
        }
        if (fetchRemote || knownGoStatus == null || knownGoStatus.isEmpty()) {
            try {
                String cursor = FeatureJson.string(cp.get("cursor"), "");
                JsonNode remote = collectorClient.get(EVENTS_PATH,
                        Map.of("cursor", cursor, "limit", "1"));
                if (remote != null && remote.get("status") != null && remote.get("status").isObject()) {
                    collector.putAll(FeatureJson.asMap(remote.get("status")));
                }
            } catch (Exception ex) {
                if (!collector.containsKey("last_error")) {
                    collector.put("last_error", ex.getMessage());
                }
            }
        }

        Map<String, Object> dbAgg = EventSupport.rowOrNull(jdbc,
                "SELECT COUNT(*) AS total, MIN(COALESCE(last_time_ms, ingest_time_ms)) AS oldest_ms, "
                        + "MAX(COALESCE(last_time_ms, ingest_time_ms)) AS newest_ms FROM k8s_events");
        Map<String, Object> database = new LinkedHashMap<>();
        database.put("total", dbAgg == null ? 0L : FeatureJson.longValue(dbAgg.get("total"), 0L));
        Long oldest = dbAgg == null ? null : EventSupport.asLong(dbAgg.get("oldest_ms"));
        Long newest = dbAgg == null ? null : EventSupport.asLong(dbAgg.get("newest_ms"));
        database.put("oldest_last_time", FeatureJson.iso(oldest));
        database.put("newest_last_time", FeatureJson.iso(newest));
        database.put("oldest_last_time_ms", oldest);
        database.put("newest_last_time_ms", newest);

        Long lagMs = lastSyncMs == null ? null : Math.max(0L, System.currentTimeMillis() - lastSyncMs);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checkpoint", checkpointJson);
        result.put("collector", collector);
        result.put("database", database);
        result.put("lag_ms", lagMs);
        result.put("syncing", syncing.get());
        if (syncError != null) {
            result.put("sync_error", syncError);
        }
        return result;
    }

    private static Long parseCursor(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
