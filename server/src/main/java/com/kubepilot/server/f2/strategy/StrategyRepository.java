package com.kubepilot.server.f2.strategy;

import com.kubepilot.server.observability.FeatureJson;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Repository
public class StrategyRepository {
    private final JdbcTemplate jdbc;

    public StrategyRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---------------- Templates ----------------

    public List<Map<String, Object>> queryTemplateRows(String componentType, String status) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (componentType != null && !componentType.isBlank()) {
            where.append(" AND component_type = ?");
            params.add(componentType);
        }
        if (status != null && !status.isBlank()) {
            where.append(" AND status = ?");
            params.add(status);
        }
        return jdbc.queryForList("SELECT * FROM service_strategy_templates" + where
                + " ORDER BY template_key ASC, version DESC, id DESC", params.toArray());
    }

    public Map<String, Object> templateRowById(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM service_strategy_templates WHERE id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> templateRowByKeyAndVersion(String templateKey, int version) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM service_strategy_templates WHERE template_key = ? AND version = ?", templateKey, version);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> latestPublishedByKey(String templateKey) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM service_strategy_templates WHERE template_key = ? AND status = 'PUBLISHED' ORDER BY version DESC LIMIT 1",
                templateKey);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public int maxTemplateVersion(String templateKey) {
        Integer v = jdbc.queryForObject(
                "SELECT COALESCE(MAX(version), 0) FROM service_strategy_templates WHERE template_key = ?", Integer.class, templateKey);
        return v == null ? 0 : v;
    }

    public long insertTemplate(Map<String, Object> t) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO service_strategy_templates
                      (template_key, version, name, component_type, status, builtin, scrape_config_json,
                       alert_config_json, metric_definitions_json, digest, created_at_ms, published_at_ms)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                    """, new String[]{"id"});
            ps.setString(1, FeatureJson.string(t.get("template_key"), ""));
            ps.setInt(2, FeatureJson.integer(t.get("version"), 1));
            ps.setString(3, FeatureJson.string(t.get("name"), ""));
            ps.setString(4, FeatureJson.string(t.get("component_type"), "*"));
            ps.setString(5, FeatureJson.string(t.get("status"), "DRAFT"));
            ps.setBoolean(6, FeatureJson.bool(t.get("builtin"), false));
            ps.setString(7, FeatureJson.json(t.getOrDefault("scrape_config", Map.of())));
            ps.setString(8, FeatureJson.json(t.getOrDefault("alert_config", Map.of())));
            ps.setString(9, FeatureJson.json(t.getOrDefault("metric_definitions", List.of())));
            ps.setString(10, FeatureJson.string(t.get("digest"), ""));
            ps.setLong(11, FeatureJson.longValue(t.get("created_at_ms"), System.currentTimeMillis()));
            Object pub = t.get("published_at_ms");
            if (pub == null) {
                ps.setNull(12, Types.BIGINT);
            } else {
                ps.setLong(12, FeatureJson.longValue(pub, 0L));
            }
            return ps;
        }, kh);
        return kh.getKey().longValue();
    }

    public int updateDraftTemplate(long id, Map<String, Object> t) {
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.put("name", FeatureJson.string(t.get("name"), ""));
        merged.put("component_type", FeatureJson.string(t.get("component_type"), "*"));
        merged.put("scrape_config_json", FeatureJson.json(t.getOrDefault("scrape_config", Map.of())));
        merged.put("alert_config_json", FeatureJson.json(t.getOrDefault("alert_config", Map.of())));
        merged.put("metric_definitions_json", FeatureJson.json(t.getOrDefault("metric_definitions", List.of())));
        merged.put("digest", FeatureJson.string(t.get("digest"), ""));
        return jdbc.update("""
                UPDATE service_strategy_templates SET name=?, component_type=?, scrape_config_json=?,
                  alert_config_json=?, metric_definitions_json=?, digest=? WHERE id=? AND status='DRAFT'
                """, merged.get("name"), merged.get("component_type"), merged.get("scrape_config_json"),
                merged.get("alert_config_json"), merged.get("metric_definitions_json"), merged.get("digest"), id);
    }

    public int publishTemplateRow(long id, String digest, long publishedAtMs) {
        return jdbc.update(
                "UPDATE service_strategy_templates SET status='PUBLISHED', digest=?, published_at_ms=? WHERE id=?",
                digest, publishedAtMs, id);
    }

    public Map<String, Object> toTemplateMap(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", row.get("id"));
        m.put("template_key", row.get("template_key"));
        m.put("version", row.get("version"));
        m.put("name", row.get("name"));
        m.put("component_type", row.get("component_type"));
        m.put("status", row.get("status"));
        m.put("builtin", boolVal(row.get("builtin")));
        m.put("scrape_config", parseObj(row.get("scrape_config_json")));
        m.put("alert_config", parseObj(row.get("alert_config_json")));
        m.put("metric_definitions", parseList(row.get("metric_definitions_json")));
        m.put("digest", row.get("digest"));
        Long created = longOrNull(row.get("created_at_ms"));
        Long published = longOrNull(row.get("published_at_ms"));
        m.put("created_at", FeatureJson.iso(created));
        m.put("published_at", FeatureJson.iso(published));
        return m;
    }

    // ---------------- Mappings ----------------

    public List<Map<String, Object>> queryMappingRows(String appType, Boolean enabled) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (appType != null && !appType.isBlank()) {
            where.append(" AND app_type = ?");
            params.add(appType);
        }
        if (enabled != null) {
            where.append(" AND enabled = ?");
            params.add(enabled);
        }
        return jdbc.queryForList("SELECT * FROM service_monitor_mappings" + where
                + " ORDER BY priority ASC, id ASC", params.toArray());
    }

    public Map<String, Object> mappingRowById(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM service_monitor_mappings WHERE id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> mappingRowByKey(String mappingKey) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM service_monitor_mappings WHERE mapping_key = ? ORDER BY version DESC, id DESC LIMIT 1", mappingKey);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public long insertMapping(Map<String, Object> m) {
        KeyHolder kh = new GeneratedKeyHolder();
        long now = System.currentTimeMillis();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO service_monitor_mappings
                      (mapping_key, version, name, app_type, framework_regex, version_regex, priority,
                       enabled, strategy_template_id, params_json, builtin, created_at_ms, updated_at_ms)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, new String[]{"id"});
            ps.setString(1, FeatureJson.string(m.get("mapping_key"), ""));
            ps.setInt(2, FeatureJson.integer(m.get("version"), 1));
            ps.setString(3, FeatureJson.string(m.get("name"), ""));
            ps.setString(4, FeatureJson.string(m.get("app_type"), "*"));
            ps.setString(5, FeatureJson.string(m.get("framework_regex"), ""));
            ps.setString(6, FeatureJson.string(m.get("version_regex"), ""));
            ps.setInt(7, FeatureJson.integer(m.get("priority"), 100));
            ps.setBoolean(8, FeatureJson.bool(m.get("enabled"), true));
            Object tid = m.get("strategy_template_id");
            if (tid == null) {
                ps.setNull(9, Types.BIGINT);
            } else {
                ps.setLong(9, FeatureJson.longValue(tid, 0L));
            }
            ps.setString(10, FeatureJson.json(m.getOrDefault("params", Map.of())));
            ps.setBoolean(11, FeatureJson.bool(m.get("builtin"), false));
            ps.setLong(12, now);
            ps.setLong(13, now);
            return ps;
        }, kh);
        return kh.getKey().longValue();
    }

    public int updateMappingRow(long id, Map<String, Object> m) {
        return jdbc.update("""
                UPDATE service_monitor_mappings SET name=?, app_type=?, framework_regex=?, version_regex=?,
                  priority=?, enabled=?, strategy_template_id=?, params_json=?, updated_at_ms=? WHERE id=?
                """, FeatureJson.string(m.get("name"), ""),
                FeatureJson.string(m.get("app_type"), "*"),
                FeatureJson.string(m.get("framework_regex"), ""),
                FeatureJson.string(m.get("version_regex"), ""),
                FeatureJson.integer(m.get("priority"), 100),
                FeatureJson.bool(m.get("enabled"), true),
                FeatureJson.longValue(m.get("strategy_template_id"), 0L),
                FeatureJson.json(m.getOrDefault("params", Map.of())),
                System.currentTimeMillis(), id);
    }

    public int deleteMappingRow(long id) {
        return jdbc.update("DELETE FROM service_monitor_mappings WHERE id = ?", id);
    }

    public int setMappingEnabled(long id, boolean enabled) {
        return jdbc.update("UPDATE service_monitor_mappings SET enabled=?, updated_at_ms=? WHERE id=?",
                enabled, System.currentTimeMillis(), id);
    }

    public Map<String, Object> toMappingMap(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", row.get("id"));
        m.put("mapping_key", row.get("mapping_key"));
        m.put("version", row.get("version"));
        m.put("name", row.get("name"));
        m.put("app_type", row.get("app_type"));
        m.put("framework_regex", row.get("framework_regex"));
        m.put("version_regex", row.get("version_regex"));
        m.put("priority", row.get("priority"));
        m.put("enabled", boolVal(row.get("enabled")));
        m.put("strategy_template_id", row.get("strategy_template_id"));
        m.put("params", parseObj(row.get("params_json")));
        m.put("builtin", boolVal(row.get("builtin")));
        Long created = longOrNull(row.get("created_at_ms"));
        Long updated = longOrNull(row.get("updated_at_ms"));
        m.put("created_at", FeatureJson.iso(created));
        m.put("updated_at", FeatureJson.iso(updated));
        return m;
    }

    // ---------------- Bindings ----------------

    public Map<String, Object> bindingRowById(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM pod_monitor_bindings WHERE id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> bindingRowByBindingKey(String bindingKey) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM pod_monitor_bindings WHERE binding_key = ? ORDER BY id DESC LIMIT 1", bindingKey);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> activeBindingByPodUid(String podUid) {
        if (podUid == null || podUid.isBlank()) {
            return null;
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM pod_monitor_bindings WHERE pod_uid = ? AND status <> 'UNBOUND' ORDER BY id DESC LIMIT 1", podUid);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> latestBindingByPod(String podUid, String namespace, String podName) {
        if (podUid != null && !podUid.isBlank()) {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT * FROM pod_monitor_bindings WHERE pod_uid = ? ORDER BY id DESC LIMIT 1", podUid);
            if (!rows.isEmpty()) {
                return rows.get(0);
            }
        }
        if (namespace != null && !namespace.isBlank() && podName != null && !podName.isBlank()) {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT * FROM pod_monitor_bindings WHERE namespace = ? AND pod_name = ? ORDER BY id DESC LIMIT 1",
                    namespace, podName);
            return rows.isEmpty() ? null : rows.get(0);
        }
        return null;
    }

    public List<Map<String, Object>> queryBindingRows(Map<String, String> filters) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (filters.get("namespace") != null && !filters.get("namespace").isBlank()) {
            where.append(" AND namespace = ?");
            params.add(filters.get("namespace"));
        }
        if (filters.get("status") != null && !filters.get("status").isBlank()) {
            where.append(" AND status = ?");
            params.add(filters.get("status"));
        }
        if (filters.get("pod_name") != null && !filters.get("pod_name").isBlank()) {
            where.append(" AND LOWER(pod_name) LIKE LOWER(?)");
            params.add("%" + filters.get("pod_name") + "%");
        }
        if (filters.get("app_type") != null && !filters.get("app_type").isBlank()) {
            where.append(" AND profile_id IN (SELECT id FROM service_profiles WHERE app_type = ?)");
            params.add(filters.get("app_type"));
        }
        return jdbc.queryForList("SELECT * FROM pod_monitor_bindings" + where + " ORDER BY id DESC", params.toArray());
    }

    public Map<String, Object> listBindings(Map<String, String> filters, int page, int pageSize) {
        List<Map<String, Object>> all = queryBindingRows(filters);
        int total = all.size();
        int from = Math.min(total, (page - 1) * pageSize);
        int to = Math.min(total, from + pageSize);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : all.subList(from, to)) {
            items.add(toBindingMap(r));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total);
        out.put("page", page);
        out.put("page_size", pageSize);
        return out;
    }

    public long insertBinding(Map<String, Object> b) {
        KeyHolder kh = new GeneratedKeyHolder();
        long now = System.currentTimeMillis();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO pod_monitor_bindings
                      (binding_key, pod_uid, namespace, pod_name, profile_id, strategy_template_id,
                       strategy_template_key, strategy_version, mapping_id, monitor_name, monitor_namespace,
                       rendered_spec_json, desired_digest, applied_digest, status, cmdb_sync_status,
                       cmdb_version, last_error, bound_at_ms, last_sync_at_ms, created_at_ms, updated_at_ms)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, new String[]{"id"});
            bindBindingParams(ps, b, now);
            ps.setLong(21, now);
            ps.setLong(22, now);
            return ps;
        }, kh);
        return kh.getKey().longValue();
    }

    public int updateBindingRow(long id, Map<String, Object> b) {
        long now = System.currentTimeMillis();
        return jdbc.update("""
                UPDATE pod_monitor_bindings SET pod_uid=?, namespace=?, pod_name=?, profile_id=?, strategy_template_id=?,
                  strategy_template_key=?, strategy_version=?, mapping_id=?, monitor_name=?, monitor_namespace=?,
                  rendered_spec_json=?, desired_digest=?, applied_digest=?, status=?, cmdb_sync_status=?,
                  cmdb_version=?, last_error=?, bound_at_ms=?, last_sync_at_ms=?, updated_at_ms=? WHERE id=?
                """,
                FeatureJson.string(b.get("pod_uid"), ""),
                FeatureJson.string(b.get("namespace"), ""),
                FeatureJson.string(b.get("pod_name"), ""),
                FeatureJson.longValue(b.get("profile_id"), 0L),
                FeatureJson.longValue(b.get("strategy_template_id"), 0L),
                FeatureJson.string(b.get("strategy_template_key"), ""),
                FeatureJson.integer(b.get("strategy_version"), 1),
                b.get("mapping_id"),
                FeatureJson.string(b.get("monitor_name"), ""),
                FeatureJson.string(b.get("monitor_namespace"), "monitoring"),
                FeatureJson.string(b.get("rendered_spec_json"), "{}"),
                FeatureJson.string(b.get("desired_digest"), ""),
                FeatureJson.string(b.get("applied_digest"), ""),
                FeatureJson.string(b.get("status"), "PENDING"),
                FeatureJson.string(b.get("cmdb_sync_status"), "PENDING"),
                FeatureJson.longValue(b.get("cmdb_version"), 1L),
                FeatureJson.string(b.get("last_error"), ""),
                b.get("bound_at_ms"),
                b.get("last_sync_at_ms"),
                now, id);
    }

    public int updateBindingSyncState(long id, String status, String appliedDigest, String lastError, long now) {
        return jdbc.update(
                "UPDATE pod_monitor_bindings SET status=?, applied_digest=?, last_error=?, last_sync_at_ms=?, updated_at_ms=? WHERE id=?",
                status, appliedDigest == null ? "" : appliedDigest, lastError == null ? "" : lastError, now, now, id);
    }

    public int markBindingUnbound(long id, String note, long now) {
        return jdbc.update(
                "UPDATE pod_monitor_bindings SET status='UNBOUND', applied_digest='', last_error=?, updated_at_ms=? WHERE id=?",
                note == null ? "" : note, now, id);
    }

    private void bindBindingParams(PreparedStatement ps, Map<String, Object> b, long now) throws java.sql.SQLException {
        ps.setString(1, FeatureJson.string(b.get("binding_key"), ""));
        ps.setString(2, FeatureJson.string(b.get("pod_uid"), ""));
        ps.setString(3, FeatureJson.string(b.get("namespace"), ""));
        ps.setString(4, FeatureJson.string(b.get("pod_name"), ""));
        ps.setLong(5, FeatureJson.longValue(b.get("profile_id"), 0L));
        ps.setLong(6, FeatureJson.longValue(b.get("strategy_template_id"), 0L));
        ps.setString(7, FeatureJson.string(b.get("strategy_template_key"), ""));
        ps.setInt(8, FeatureJson.integer(b.get("strategy_version"), 1));
        Object mid = b.get("mapping_id");
        if (mid == null) {
            ps.setNull(9, Types.BIGINT);
        } else {
            ps.setLong(9, FeatureJson.longValue(mid, 0L));
        }
        ps.setString(10, FeatureJson.string(b.get("monitor_name"), ""));
        ps.setString(11, FeatureJson.string(b.get("monitor_namespace"), "monitoring"));
        ps.setString(12, FeatureJson.string(b.get("rendered_spec_json"), "{}"));
        ps.setString(13, FeatureJson.string(b.get("desired_digest"), ""));
        ps.setString(14, FeatureJson.string(b.get("applied_digest"), ""));
        ps.setString(15, FeatureJson.string(b.get("status"), "PENDING"));
        ps.setString(16, FeatureJson.string(b.get("cmdb_sync_status"), "PENDING"));
        ps.setLong(17, FeatureJson.longValue(b.get("cmdb_version"), 1L));
        ps.setString(18, FeatureJson.string(b.get("last_error"), ""));
        Object boundAt = b.get("bound_at_ms");
        if (boundAt == null) {
            ps.setNull(19, Types.BIGINT);
        } else {
            ps.setLong(19, FeatureJson.longValue(boundAt, now));
        }
        Object syncAt = b.get("last_sync_at_ms");
        if (syncAt == null) {
            ps.setNull(20, Types.BIGINT);
        } else {
            ps.setLong(20, FeatureJson.longValue(syncAt, now));
        }
    }

    public Map<String, Object> toBindingMap(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", row.get("id"));
        m.put("binding_key", row.get("binding_key"));
        m.put("pod_uid", row.get("pod_uid"));
        m.put("namespace", row.get("namespace"));
        m.put("pod_name", row.get("pod_name"));
        m.put("profile_id", row.get("profile_id"));
        m.put("strategy_template_id", row.get("strategy_template_id"));
        m.put("strategy_template_key", row.get("strategy_template_key"));
        m.put("strategy_version", row.get("strategy_version"));
        m.put("mapping_id", row.get("mapping_id"));
        m.put("monitor_name", row.get("monitor_name"));
        m.put("monitor_namespace", row.get("monitor_namespace"));
        m.put("rendered_spec", parseObj(row.get("rendered_spec_json")));
        m.put("desired_digest", row.get("desired_digest"));
        m.put("applied_digest", row.get("applied_digest"));
        m.put("status", row.get("status"));
        m.put("cmdb_sync_status", row.get("cmdb_sync_status"));
        m.put("cmdb_version", row.get("cmdb_version"));
        m.put("last_error", row.get("last_error"));
        m.put("bound_at", FeatureJson.iso(longOrNull(row.get("bound_at_ms"))));
        m.put("last_sync_at", FeatureJson.iso(longOrNull(row.get("last_sync_at_ms"))));
        m.put("created_at", FeatureJson.iso(longOrNull(row.get("created_at_ms"))));
        m.put("updated_at", FeatureJson.iso(longOrNull(row.get("updated_at_ms"))));
        return m;
    }

    // ---------------- Profiles ----------------

    public Map<String, Object> profileRowById(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM service_profiles WHERE id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> profileRowByPodUid(String podUid) {
        if (podUid == null || podUid.isBlank()) {
            return null;
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM service_profiles WHERE pod_uid = ?", podUid);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> profileRowByNamespaceAndPodName(String ns, String podName) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM service_profiles WHERE namespace = ? AND pod_name = ? ORDER BY updated_at_ms DESC LIMIT 1",
                ns, podName);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<Map<String, Object>> queryProfileRows(String namespace) {
        if (namespace != null && !namespace.isBlank()) {
            return jdbc.queryForList("SELECT * FROM service_profiles WHERE namespace = ? ORDER BY id ASC", namespace);
        }
        return jdbc.queryForList("SELECT * FROM service_profiles ORDER BY id ASC");
    }

    public Map<String, Object> toProfileSummary(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", row.get("id"));
        m.put("pod_uid", row.get("pod_uid"));
        m.put("namespace", row.get("namespace"));
        m.put("pod_name", row.get("pod_name"));
        m.put("workload_kind", row.get("workload_kind"));
        m.put("workload_name", row.get("workload_name"));
        m.put("app_type", row.get("app_type"));
        m.put("framework", row.get("framework"));
        m.put("version", row.get("version"));
        m.put("management_port", row.get("management_port"));
        m.put("metrics_path", row.get("metrics_path"));
        m.put("protocol", row.get("protocol"));
        m.put("ports", parseList(row.get("ports_json")));
        m.put("labels", parseObj(row.get("labels_json")));
        m.put("metadata_fingerprint", row.get("metadata_fingerprint"));
        m.put("discovery_status", row.get("discovery_status"));
        m.put("profile_version", row.get("profile_version"));
        m.put("cmdb_version", row.get("cmdb_version"));
        m.put("cmdb_sync_status", row.get("cmdb_sync_status"));
        return m;
    }

    static Map<String, Object> parseObj(Object raw) {
        if (raw instanceof Map<?, ?>) {
            return FeatureJson.asMap(raw);
        }
        if (raw == null) {
            return new LinkedHashMap<>();
        }
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) {
            return new LinkedHashMap<>();
        }
        try {
            return FeatureJson.map(s);
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    static List<Object> parseList(Object raw) {
        if (raw instanceof List<?>) {
            return FeatureJson.asList(raw);
        }
        if (raw == null) {
            return new ArrayList<>();
        }
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) {
            return new ArrayList<>();
        }
        try {
            List<Object> out = new ArrayList<>();
            for (Object o : FeatureJson.list(s)) {
                out.add(o);
            }
            return out;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    static boolean boolVal(Object o) {
        if (o instanceof Boolean b) {
            return b;
        }
        return o != null && ("1".equals(String.valueOf(o)) || Boolean.parseBoolean(String.valueOf(o)));
    }

    static Long longOrNull(Object o) {
        if (o == null) {
            return null;
        }
        return FeatureJson.longValue(o, 0L);
    }
}
