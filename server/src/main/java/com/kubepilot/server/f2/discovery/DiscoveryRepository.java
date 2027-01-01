package com.kubepilot.server.f2.discovery;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.kubepilot.server.observability.FeatureJson;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class DiscoveryRepository {
    private final JdbcTemplate jdbc;

    public DiscoveryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---------- Rules ----------

    public List<Map<String, Object>> queryRuleRows(String appType, String componentType, String status, Boolean enabled) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (appType != null && !appType.isBlank()) {
            where.append(" AND app_type = ?");
            params.add(appType);
        }
        if (componentType != null && !componentType.isBlank()) {
            where.append(" AND component_type = ?");
            params.add(componentType);
        }
        if (status != null && !status.isBlank()) {
            where.append(" AND status = ?");
            params.add(status);
        }
        if (enabled != null) {
            where.append(" AND enabled = ?");
            params.add(enabled);
        }
        return jdbc.queryForList("SELECT * FROM service_discovery_rules" + where
                + " ORDER BY priority ASC, version DESC, id DESC", params.toArray());
    }

    public Map<String, Object> ruleRowById(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM service_discovery_rules WHERE id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> ruleRowByKeyAndVersion(String ruleKey, int version) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM service_discovery_rules WHERE rule_key = ? AND version = ?", ruleKey, version);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public int maxRuleVersion(String ruleKey) {
        Integer v = jdbc.queryForObject("SELECT COALESCE(MAX(version), 0) FROM service_discovery_rules WHERE rule_key = ?",
                Integer.class, ruleKey);
        return v == null ? 0 : v;
    }

    public List<Map<String, Object>> publishedEnabledRuleRows() {
        return jdbc.queryForList(
                "SELECT * FROM service_discovery_rules WHERE status = 'PUBLISHED' AND enabled = true ORDER BY priority ASC, version DESC, id ASC");
    }

    public long insertRule(Map<String, Object> r) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO service_discovery_rules (rule_key, version, name, app_type, component_type, status, enabled, "
                            + "priority, builtin, match_conditions_json, probes_json, metadata_mapping_json, fallback_json, digest, "
                            + "created_at_ms, published_at_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    new String[]{"id"});
            ps.setString(1, str(r.get("rule_key")));
            ps.setInt(2, num(r.get("version"), 1));
            ps.setString(3, str(r.get("name")));
            ps.setString(4, str(r.get("app_type")));
            ps.setString(5, str(r.get("component_type")));
            ps.setString(6, str(r.get("status")));
            ps.setBoolean(7, bool(r.get("enabled"), true));
            ps.setInt(8, num(r.get("priority"), 100));
            ps.setBoolean(9, bool(r.get("builtin"), false));
            ps.setString(10, jsonText(r, "match_conditions_json", "match_conditions", Map.of()));
            ps.setString(11, jsonText(r, "probes_json", "probes", List.of()));
            ps.setString(12, jsonText(r, "metadata_mapping_json", "metadata_mapping", Map.of()));
            ps.setString(13, jsonText(r, "fallback_json", "fallback", Map.of()));
            ps.setString(14, str(r.get("digest")));
            ps.setLong(15, r.get("created_at_ms") == null ? System.currentTimeMillis() : FeatureJson.longValue(r.get("created_at_ms"), System.currentTimeMillis()));
            if (r.get("published_at_ms") == null) {
                ps.setObject(16, null);
            } else {
                ps.setLong(16, FeatureJson.longValue(r.get("published_at_ms"), System.currentTimeMillis()));
            }
            return ps;
        }, kh);
        Number key = kh.getKey();
        return key == null ? 0L : key.longValue();
    }

    public int updateDraftRule(long id, Map<String, Object> r) {
        return jdbc.update(
                "UPDATE service_discovery_rules SET rule_key = COALESCE(NULLIF(?, ''), rule_key), name = ?, app_type = ?, component_type = ?, enabled = ?, "
                        + "priority = ?, match_conditions_json = ?, probes_json = ?, metadata_mapping_json = ?, fallback_json = ?, digest = ? "
                        + "WHERE id = ? AND status = 'DRAFT'",
                str(r.get("rule_key")), str(r.get("name")), str(r.get("app_type")), str(r.get("component_type")),
                bool(r.get("enabled"), true), num(r.get("priority"), 100),
                jsonText(r, "match_conditions_json", "match_conditions", Map.of()),
                jsonText(r, "probes_json", "probes", List.of()),
                jsonText(r, "metadata_mapping_json", "metadata_mapping", Map.of()),
                jsonText(r, "fallback_json", "fallback", Map.of()),
                str(r.get("digest")), id);
    }

    private static String jsonText(Map<String, Object> r, String jsonKey, String objKey, Object defaultVal) {
        Object rawJson = r.get(jsonKey);
        if (rawJson instanceof String s && !s.isBlank()) {
            return s;
        }
        Object obj = r.get(objKey);
        return FeatureJson.json(obj == null ? defaultVal : obj);
    }

    public int publishRuleRow(long id, String digest, long publishedAtMs) {
        return jdbc.update(
                "UPDATE service_discovery_rules SET status = 'PUBLISHED', digest = ?, published_at_ms = ? WHERE id = ? AND status = 'DRAFT'",
                digest, publishedAtMs, id);
    }

    public void archivePublishedByKey(String ruleKey, long exceptId) {
        jdbc.update("UPDATE service_discovery_rules SET status = 'ARCHIVED', enabled = false WHERE rule_key = ? AND status = 'PUBLISHED' AND id <> ?",
                ruleKey, exceptId);
    }

    public int archiveRule(long id) {
        return jdbc.update("UPDATE service_discovery_rules SET status = 'ARCHIVED', enabled = false WHERE id = ?", id);
    }

    public int setRuleEnabled(long id, boolean enabled) {
        return jdbc.update("UPDATE service_discovery_rules SET enabled = ? WHERE id = ?", enabled, id);
    }

    public Map<String, Object> toRuleMap(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", row.get("id"));
        m.put("rule_key", row.get("rule_key"));
        m.put("version", row.get("version"));
        m.put("name", row.get("name"));
        m.put("app_type", row.get("app_type"));
        m.put("component_type", row.get("component_type"));
        m.put("status", row.get("status"));
        m.put("enabled", bool(row.get("enabled"), true));
        m.put("priority", row.get("priority"));
        m.put("builtin", bool(row.get("builtin"), false));
        m.put("match_conditions", FeatureJson.map(str(row.get("match_conditions_json"))));
        m.put("probes", FeatureJson.list(str(row.get("probes_json"))));
        m.put("metadata_mapping", FeatureJson.map(str(row.get("metadata_mapping_json"))));
        m.put("fallback", FeatureJson.map(str(row.get("fallback_json"))));
        m.put("digest", row.get("digest"));
        m.put("created_at", FeatureJson.iso(asLongObj(row.get("created_at_ms"))));
        m.put("published_at", FeatureJson.iso(asLongObj(row.get("published_at_ms"))));
        return m;
    }

    // ---------- Tasks ----------

    public long insertTask(String taskType, Map<String, Object> scope, String status, int totalCount,
                           String createdBy, String dedupeKey, long nowMs) {
        KeyHolder kh = new GeneratedKeyHolder();
        String scopeJson = FeatureJson.json(scope);
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO service_discovery_tasks (task_type, scope_json, status, total_count, created_by, dedupe_key, "
                            + "created_at_ms, updated_at_ms) VALUES (?,?,?,?,?,?,?,?)",
                    new String[]{"id"});
            ps.setString(1, taskType);
            ps.setString(2, scopeJson);
            ps.setString(3, status);
            ps.setInt(4, totalCount);
            ps.setString(5, createdBy);
            ps.setString(6, dedupeKey);
            ps.setLong(7, nowMs);
            ps.setLong(8, nowMs);
            return ps;
        }, kh);
        Number key = kh.getKey();
        return key == null ? 0L : key.longValue();
    }

    public Map<String, Object> findActiveTaskByDedupe(String dedupeKey) {
        if (dedupeKey == null || dedupeKey.isBlank()) {
            return null;
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM service_discovery_tasks WHERE dedupe_key = ? AND status IN ('PENDING','RUNNING') ORDER BY id DESC LIMIT 1",
                dedupeKey);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> taskRowById(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM service_discovery_tasks WHERE id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> listTasks(String status, int page, int pageSize) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (status != null && !status.isBlank()) {
            where.append(" AND status = ?");
            params.add(status);
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM service_discovery_tasks" + where, Long.class, params.toArray());
        List<Object> qp = new ArrayList<>(params);
        qp.add(pageSize);
        qp.add((page - 1) * pageSize);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM service_discovery_tasks" + where + " ORDER BY id DESC LIMIT ? OFFSET ?", qp.toArray());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(toTaskMap(r));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total == null ? 0L : total);
        out.put("page", page);
        out.put("page_size", pageSize);
        return out;
    }

    public void markTaskRunning(long id, long nowMs) {
        jdbc.update("UPDATE service_discovery_tasks SET status = 'RUNNING', started_at_ms = COALESCE(started_at_ms, ?), updated_at_ms = ? WHERE id = ?",
                nowMs, nowMs, id);
    }

    public void finishTask(long id, String status, int total, int succeeded, int undiscoverable, int failed, int skipped,
                           String errorSummary, long nowMs) {
        jdbc.update("UPDATE service_discovery_tasks SET status = ?, total_count = ?, succeeded_count = ?, undiscoverable_count = ?, "
                        + "failed_count = ?, skipped_count = ?, error_summary = ?, finished_at_ms = ?, updated_at_ms = ? WHERE id = ?",
                status, total, succeeded, undiscoverable, failed, skipped, errorSummary == null ? "" : errorSummary, nowMs, nowMs, id);
    }

    public void touchTask(long id, long nowMs) {
        jdbc.update("UPDATE service_discovery_tasks SET updated_at_ms = ? WHERE id = ?", nowMs, id);
    }

    public void incrementTaskRetry(long id, long nowMs) {
        jdbc.update("UPDATE service_discovery_tasks SET retry_count = retry_count + 1, status = 'PENDING', error_summary = '', "
                + "finished_at_ms = NULL, updated_at_ms = ? WHERE id = ?", nowMs, id);
    }

    public void setTaskStatus(long id, String status, long nowMs) {
        jdbc.update("UPDATE service_discovery_tasks SET status = ?, updated_at_ms = ? WHERE id = ?", status, nowMs, id);
    }

    public long insertItem(long taskId, Map<String, Object> pod, Map<String, Object> rule, String idempotencyKey) {
        KeyHolder kh = new GeneratedKeyHolder();
        String podUid = str(pod.get("uid") != null ? pod.get("uid") : pod.get("pod_uid"));
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO service_discovery_items (task_id, pod_uid, namespace, pod_name, rule_id, rule_key, rule_version, "
                            + "idempotency_key, status, attempt) VALUES (?,?,?,?,?,?,?,?, 'PENDING', 0)",
                    new String[]{"id"});
            ps.setLong(1, taskId);
            ps.setString(2, podUid);
            ps.setString(3, str(pod.get("namespace")));
            ps.setString(4, str(pod.get("name") != null ? pod.get("name") : pod.get("pod_name")));
            if (rule == null || rule.get("id") == null) {
                ps.setObject(5, null);
            } else {
                ps.setLong(5, num(rule.get("id"), 0));
            }
            ps.setString(6, rule == null ? "" : str(rule.get("rule_key")));
            ps.setInt(7, rule == null ? 0 : num(rule.get("version"), 0));
            ps.setString(8, idempotencyKey);
            return ps;
        }, kh);
        Number key = kh.getKey();
        return key == null ? 0L : key.longValue();
    }

    public List<Map<String, Object>> itemRowsByTask(long taskId) {
        return jdbc.queryForList("SELECT * FROM service_discovery_items WHERE task_id = ? ORDER BY id ASC", taskId);
    }

    public List<Map<String, Object>> pendingItemRows(long taskId) {
        return jdbc.queryForList("SELECT * FROM service_discovery_items WHERE task_id = ? AND status = 'PENDING' ORDER BY id ASC", taskId);
    }

    public void markItemRunning(long itemId, long nowMs) {
        jdbc.update("UPDATE service_discovery_items SET status = 'RUNNING', attempt = attempt + 1, started_at_ms = ?, "
                + "finished_at_ms = NULL, error_message = '', next_retry_at_ms = NULL WHERE id = ?", nowMs, itemId);
    }

    public void finishItem(long itemId, String status, Long profileId, String error, Long nextRetryAtMs, long nowMs) {
        jdbc.update("UPDATE service_discovery_items SET status = ?, profile_id = ?, error_message = ?, next_retry_at_ms = ?, finished_at_ms = ? WHERE id = ?",
                status, profileId, error == null ? "" : (error.length() <= 2000 ? error : error.substring(0, 2000)), nextRetryAtMs, nowMs, itemId);
    }

    public int resetRetryableItems(long taskId) {
        return jdbc.update("UPDATE service_discovery_items SET status = 'PENDING', next_retry_at_ms = NULL, error_message = '' "
                + "WHERE task_id = ? AND status IN ('FAILED', 'UNDISCOVERABLE')", taskId);
    }

    public List<Long> taskIdsWithDueAutoRetry(long nowMs, int limit) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT DISTINCT task_id FROM service_discovery_items WHERE status = 'PENDING' AND next_retry_at_ms IS NOT NULL "
                        + "AND next_retry_at_ms <= ? AND attempt < 3 ORDER BY task_id ASC LIMIT ?", nowMs, limit);
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            ids.add(((Number) r.get("task_id")).longValue());
        }
        return ids;
    }

    public List<Map<String, Object>> autoRetryPendingItems(long taskId) {
        return jdbc.queryForList("SELECT * FROM service_discovery_items WHERE task_id = ? AND status = 'PENDING' "
                + "AND next_retry_at_ms IS NOT NULL AND attempt < 3 ORDER BY id ASC", taskId);
    }

    public Map<String, Object> toTaskMap(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", row.get("id"));
        m.put("task_type", row.get("task_type"));
        m.put("scope", FeatureJson.map(str(row.get("scope_json"))));
        m.put("status", row.get("status"));
        m.put("total_count", row.get("total_count"));
        m.put("succeeded_count", row.get("succeeded_count"));
        m.put("undiscoverable_count", row.get("undiscoverable_count"));
        m.put("failed_count", row.get("failed_count"));
        m.put("skipped_count", row.get("skipped_count"));
        m.put("retry_count", row.get("retry_count"));
        m.put("error_summary", row.get("error_summary"));
        m.put("created_by", row.get("created_by"));
        m.put("created_at", FeatureJson.iso(asLongObj(row.get("created_at_ms"))));
        m.put("started_at", FeatureJson.iso(asLongObj(row.get("started_at_ms"))));
        m.put("finished_at", FeatureJson.iso(asLongObj(row.get("finished_at_ms"))));
        return m;
    }

    public Map<String, Object> toItemMap(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", row.get("id"));
        m.put("task_id", row.get("task_id"));
        m.put("pod_uid", row.get("pod_uid"));
        m.put("namespace", row.get("namespace"));
        m.put("pod_name", row.get("pod_name"));
        m.put("rule_id", row.get("rule_id"));
        m.put("rule_key", row.get("rule_key"));
        m.put("rule_version", row.get("rule_version"));
        m.put("idempotency_key", row.get("idempotency_key"));
        m.put("status", row.get("status"));
        m.put("attempt", row.get("attempt"));
        m.put("next_retry_at_ms", row.get("next_retry_at_ms"));
        m.put("profile_id", row.get("profile_id"));
        m.put("error_message", row.get("error_message"));
        m.put("started_at", FeatureJson.iso(asLongObj(row.get("started_at_ms"))));
        m.put("finished_at", FeatureJson.iso(asLongObj(row.get("finished_at_ms"))));
        return m;
    }

    // ---------- Profiles ----------

    public Map<String, Object> profileRowByPodUid(String podUid) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM service_profiles WHERE pod_uid = ?", podUid);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> profileRowById(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM service_profiles WHERE id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> profileRowByNamespaceAndPodName(String namespace, String podName) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM service_profiles WHERE namespace = ? AND pod_name = ? ORDER BY last_discovered_at_ms DESC, id DESC LIMIT 1",
                namespace, podName);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<Map<String, Object>> allProfileRows() {
        return jdbc.queryForList("SELECT * FROM service_profiles");
    }

    public List<Map<String, Object>> profileRowsByWorkload(String namespace, String workloadKind, String workloadName) {
        return jdbc.queryForList(
                "SELECT * FROM service_profiles WHERE namespace = ? AND workload_kind = ? AND workload_name = ? ORDER BY id ASC",
                namespace, workloadKind, workloadName);
    }

    public Map<String, Object> listProfiles(Map<String, String> filters, int page, int pageSize) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();
        for (String col : List.of("namespace", "app_type", "component_type", "discovery_status", "workload_name", "pod_name")) {
            String val = filters.get(col);
            if (val != null && !val.isBlank()) {
                where.append(" AND ").append(col).append(" = ?");
                params.add(val);
            }
        }
        String keyword = filters.get("keyword");
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND (LOWER(pod_name) LIKE LOWER(?) OR LOWER(workload_name) LIKE LOWER(?) OR LOWER(version) LIKE LOWER(?))");
            String like = "%" + keyword + "%";
            params.add(like);
            params.add(like);
            params.add(like);
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM service_profiles" + where, Long.class, params.toArray());
        List<Object> qp = new ArrayList<>(params);
        qp.add(pageSize);
        qp.add((page - 1) * pageSize);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM service_profiles" + where + " ORDER BY namespace ASC, pod_name ASC LIMIT ? OFFSET ?", qp.toArray());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(toProfileMap(r));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total == null ? 0L : total);
        out.put("page", page);
        out.put("page_size", pageSize);
        return out;
    }

    public void deleteProfileById(long id) {
        jdbc.update("DELETE FROM service_profiles WHERE id = ?", id);
    }

    public void touchProfileLastSeen(long id, long nowMs) {
        jdbc.update("UPDATE service_profiles SET last_seen_at_ms = ? WHERE id = ?", nowMs, id);
    }

    public Map<String, Object> toProfileMap(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (String col : List.of("id", "pod_uid", "namespace", "pod_name", "node_name", "workload_kind", "workload_name",
                "service_name", "app_type", "component_type", "framework", "version", "jvm_version", "pid", "management_port",
                "metrics_path", "protocol", "jvm_args", "confidence", "discovery_status", "metadata_fingerprint", "image",
                "image_id", "profile_version", "cmdb_version", "cmdb_sync_status", "cmdb_sync_error")) {
            m.put(col, row.get(col));
        }
        List<Integer> ports = new ArrayList<>();
        for (Object o : FeatureJson.list(str(row.get("ports_json")))) {
            int p = FeatureJson.integer(o, 0);
            if (p > 0) {
                ports.add(p);
            }
        }
        m.put("ports", ports);
        m.put("labels", FeatureJson.map(str(row.get("labels_json"))));
        m.put("annotations", FeatureJson.map(str(row.get("annotations_json"))));
        m.put("evidence", FeatureJson.map(str(row.get("evidence_json"))));
        m.put("last_discovered_at", FeatureJson.iso(asLongObj(row.get("last_discovered_at_ms"))));
        m.put("last_seen_at", FeatureJson.iso(asLongObj(row.get("last_seen_at_ms"))));
        m.put("created_at", FeatureJson.iso(asLongObj(row.get("created_at_ms"))));
        m.put("updated_at", FeatureJson.iso(asLongObj(row.get("updated_at_ms"))));
        return m;
    }

    // ---------- CMDB ----------

    public Map<String, Object> cmdbRowByWorkloadKey(String workloadKey) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM service_cmdb_records WHERE workload_key = ?", workloadKey);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> cmdbRowById(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM service_cmdb_records WHERE id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<Map<String, Object>> cmdbRowsBySyncStatuses(List<String> statuses) {
        if (statuses == null || statuses.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", statuses.stream().map(s -> "?").toList());
        return jdbc.queryForList("SELECT * FROM service_cmdb_records WHERE sync_status IN (" + placeholders + ") ORDER BY id ASC LIMIT 500",
                statuses.toArray());
    }

    public Map<String, Object> listCmdb(String namespace, String appType, String keyword, int page, int pageSize) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (namespace != null && !namespace.isBlank()) {
            where.append(" AND namespace = ?");
            params.add(namespace);
        }
        if (appType != null && !appType.isBlank()) {
            where.append(" AND app_type = ?");
            params.add(appType);
        }
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND (LOWER(workload_name) LIKE LOWER(?) OR LOWER(framework) LIKE LOWER(?) OR LOWER(workload_key) LIKE LOWER(?))");
            String like = "%" + keyword + "%";
            params.add(like);
            params.add(like);
            params.add(like);
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM service_cmdb_records" + where, Long.class, params.toArray());
        List<Object> qp = new ArrayList<>(params);
        qp.add(pageSize);
        qp.add((page - 1) * pageSize);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM service_cmdb_records" + where + " ORDER BY id DESC LIMIT ? OFFSET ?", qp.toArray());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(toCmdbMap(r));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total == null ? 0L : total);
        out.put("page", page);
        out.put("page_size", pageSize);
        return out;
    }

    public Map<String, Object> toCmdbMap(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (String col : List.of("id", "workload_key", "namespace", "workload_kind", "workload_name", "app_type",
                "framework", "module_type", "source", "version", "sync_status", "last_error")) {
            m.put(col, row.get(col));
        }
        m.put("versions", FeatureJson.list(str(row.get("versions_json"))));
        m.put("payload", FeatureJson.map(str(row.get("payload_json"))));
        m.put("last_sync_at", FeatureJson.iso(asLongObj(row.get("last_sync_at_ms"))));
        m.put("created_at", FeatureJson.iso(asLongObj(row.get("created_at_ms"))));
        m.put("updated_at", FeatureJson.iso(asLongObj(row.get("updated_at_ms"))));
        return m;
    }

    static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    static int num(Object o, int fallback) {
        return o instanceof Number n ? n.intValue() : FeatureJson.integer(o, fallback);
    }

    static boolean bool(Object o, boolean fallback) {
        return FeatureJson.bool(o, fallback);
    }

    static Long asLongObj(Object o) {
        return o instanceof Number n ? Long.valueOf(n.longValue()) : (o == null ? null : FeatureJson.longValue(o, 0L));
    }
}
