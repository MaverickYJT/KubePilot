package com.kubepilot.server.f1;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.observability.FeatureJson;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

@Service
public class MappingService {
    public static final String STATUS_DRAFT = "DRAFT";
    public static final String STATUS_PUBLISHED = "PUBLISHED";
    public static final String STATUS_ARCHIVED = "ARCHIVED";

    private final JdbcTemplate jdbc;
    private final MetricCodeCatalog catalog;

    public MappingService(JdbcTemplate jdbc, MetricCodeCatalog catalog) {
        this.jdbc = jdbc;
        this.catalog = catalog;
    }

    public Map<String, Object> list(String componentType, String status) {
        StringBuilder sql = new StringBuilder("SELECT * FROM metric_mappings WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (componentType != null && !componentType.isBlank()) {
            String normalized = ComponentTypes.normalize(componentType);
            if (normalized == null) {
                throw FeatureException.badRequest("Invalid component_type: " + componentType);
            }
            sql.append(" AND component_type = ?");
            args.add(normalized);
        }
        if (status != null && !status.isBlank()) {
            sql.append(" AND UPPER(status) = UPPER(?)");
            args.add(status.trim());
        }
        sql.append(" ORDER BY mapping_key ASC, version DESC, id DESC");
        List<Map<String, Object>> rows = jdbc.query(sql.toString(), this::mapRow, args.toArray());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            items.add(toView(row));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        return out;
    }

    public Map<String, Object> getRow(long id) {
        List<Map<String, Object>> rows = jdbc.query("SELECT * FROM metric_mappings WHERE id = ?",
                this::mapRow, id);
        if (rows.isEmpty()) {
            throw FeatureException.notFound("Mapping not found: " + id);
        }
        return rows.get(0);
    }

    public Map<String, Object> get(long id) {
        return toView(getRow(id));
    }

    public Map<String, Object> create(Map<String, Object> body) {
        Map<String, Object> norm = normalize(body, null);
        String key = (String) norm.get("mapping_key");
        int version;
        if (body.get("version") != null && !String.valueOf(body.get("version")).isBlank()) {
            version = FeatureJson.integer(body.get("version"), 1);
            if (version < 1) {
                throw FeatureException.badRequest("version must be >= 1");
            }
        } else {
            Integer max = jdbc.queryForObject(
                    "SELECT COALESCE(MAX(version), 0) FROM metric_mappings WHERE mapping_key = ?",
                    Integer.class, key);
            version = (max == null ? 0 : max) + 1;
        }
        norm.put("version", version);
        long now = System.currentTimeMillis();
        String digest = digestOf(norm);
        KeyHolder kh = new GeneratedKeyHolder();
        try {
            jdbc.update(con -> {
                var ps = con.prepareStatement(
                        "INSERT INTO metric_mappings (mapping_key, version, component_type, target_metric_code, "
                                + "source_metric, source_pattern, promql_template, unit, value_multiplier, value_offset, "
                                + "tag_mappings, default_labels, priority, status, description, digest, created_by, "
                                + "created_at_ms, published_at_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        new String[]{"id"});
                ps.setString(1, key);
                ps.setInt(2, version);
                ps.setString(3, (String) norm.get("component_type"));
                ps.setString(4, (String) norm.get("target_metric_code"));
                ps.setString(5, (String) norm.get("source_metric"));
                ps.setString(6, (String) norm.get("source_pattern"));
                ps.setString(7, (String) norm.get("promql_template"));
                ps.setString(8, (String) norm.get("unit"));
                ps.setDouble(9, (Double) norm.get("value_multiplier"));
                ps.setDouble(10, (Double) norm.get("value_offset"));
                ps.setString(11, FeatureJson.json(norm.get("tag_mappings")));
                ps.setString(12, FeatureJson.json(norm.get("default_labels")));
                ps.setInt(13, (Integer) norm.get("priority"));
                ps.setString(14, STATUS_DRAFT);
                ps.setString(15, (String) norm.get("description"));
                ps.setString(16, digest);
                ps.setString(17, "local-dev");
                ps.setLong(18, now);
                ps.setNull(19, java.sql.Types.BIGINT);
                return ps;
            }, kh);
        } catch (DuplicateKeyException ex) {
            throw FeatureException.conflict("Mapping already exists for mapping_key=" + key + ", version=" + version);
        }
        Number id = kh.getKey();
        return get(id == null ? findId(key, version) : id.longValue());
    }

    private long findId(String key, int version) {
        Long id = jdbc.queryForObject("SELECT id FROM metric_mappings WHERE mapping_key = ? AND version = ?",
                Long.class, key, version);
        return id == null ? 0 : id;
    }

    public Map<String, Object> update(long id, Map<String, Object> body) {
        Map<String, Object> existing = getRow(id);
        if (!STATUS_DRAFT.equals(existing.get("status"))) {
            throw FeatureException.conflict("PUBLISHED mapping is immutable; create a new version of mapping_key or a new draft");
        }
        Map<String, Object> merged = new LinkedHashMap<>(toView(existing));
        merged.putAll(body);
        Map<String, Object> norm = normalize(merged, (String) existing.get("mapping_key"));
        norm.put("version", existing.get("version"));
        String digest = digestOf(norm);
        jdbc.update("UPDATE metric_mappings SET component_type=?, target_metric_code=?, source_metric=?, "
                        + "source_pattern=?, promql_template=?, unit=?, value_multiplier=?, value_offset=?, "
                        + "tag_mappings=?, default_labels=?, priority=?, description=?, digest=? WHERE id=?",
                norm.get("component_type"), norm.get("target_metric_code"), norm.get("source_metric"),
                norm.get("source_pattern"), norm.get("promql_template"), norm.get("unit"),
                norm.get("value_multiplier"), norm.get("value_offset"),
                FeatureJson.json(norm.get("tag_mappings")), FeatureJson.json(norm.get("default_labels")),
                norm.get("priority"), norm.get("description"), digest, id);
        return get(id);
    }

    public Map<String, Object> publish(long id) {
        Map<String, Object> row = getRow(id);
        if (STATUS_PUBLISHED.equals(row.get("status"))) {
            return toView(row);
        }
        long now = System.currentTimeMillis();
        String key = (String) row.get("mapping_key");
        jdbc.update("UPDATE metric_mappings SET status=? WHERE mapping_key=? AND status=? AND id<>?",
                STATUS_ARCHIVED, key, STATUS_PUBLISHED, id);
        jdbc.update("UPDATE metric_mappings SET status=?, published_at_ms=? WHERE id=?",
                STATUS_PUBLISHED, now, id);
        return get(id);
    }

    public Map<String, Object> archive(long id) {
        getRow(id);
        jdbc.update("UPDATE metric_mappings SET status=? WHERE id=?", STATUS_ARCHIVED, id);
        return get(id);
    }

    public Map<String, Object> test(Map<String, Object> body) {
        Map<String, Object> mapping;
        if (body.get("mapping_id") != null) {
            mapping = toView(getRow(FeatureJson.longValue(body.get("mapping_id"), 0)));
        } else if (body.get("mapping") instanceof Map<?, ?> m) {
            mapping = normalize(FeatureJson.asMap(m), null);
            mapping.put("id", null);
            mapping.put("version", FeatureJson.integer(m.get("version"), 1));
        } else {
            throw FeatureException.badRequest("Either mapping_id or mapping is required");
        }
        Map<String, Object> sample = body.get("sample") instanceof Map<?, ?> s
                ? FeatureJson.asMap(s) : Map.of();
        String metricName = firstNonBlank(
                FeatureJson.string(sample.get("metric"), null),
                FeatureJson.string(sample.get("__name__"), null));
        if (metricName == null) {
            Map<String, Object> sampleLabels = FeatureJson.asMap(sample.get("labels"));
            metricName = FeatureJson.string(sampleLabels.get("__name__"), null);
        }

        String pattern = (String) mapping.get("source_pattern");
        String sourceMetric = (String) mapping.get("source_metric");
        boolean matched = false;
        String error = null;

        if (pattern != null && !pattern.isBlank()) {
            try {
                Pattern p = Pattern.compile(pattern);
                if (metricName != null && p.matcher(metricName).find()) {
                    matched = true;
                } else {
                    error = "source_pattern /" + pattern + "/ did not match sample metric '" + metricName + "'";
                }
            } catch (PatternSyntaxException ex) {
                error = "Invalid source_pattern regex: " + ex.getMessage();
            }
        } else if (sourceMetric != null && !sourceMetric.isBlank()) {
            matched = sourceMetric.equals(metricName);
            if (!matched) {
                error = "Sample metric '" + metricName + "' does not equal source_metric '" + sourceMetric + "'";
            }
        } else {
            error = "Mapping has neither source_pattern nor source_metric to match sample";
        }

        Map<String, Object> labels = transformLabels(mapping, FeatureJson.asMap(sample.get("labels")));

        Double value = null;
        if (sample.get("value") != null && !String.valueOf(sample.get("value")).isBlank()) {
            try {
                double raw = sample.get("value") instanceof Number n
                        ? n.doubleValue() : Double.parseDouble(String.valueOf(sample.get("value")));
                value = raw * (Double) mapping.get("value_multiplier") + (Double) mapping.get("value_offset");
            } catch (NumberFormatException ex) {
                error = error == null ? "Invalid sample value: " + sample.get("value") : error;
            }
        }

        String promql = effectivePromql(mapping, Map.of());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("matched", matched);
        out.put("target_metric_code", mapping.get("target_metric_code"));
        out.put("unit", mapping.get("unit"));
        out.put("labels", labels);
        out.put("value", value);
        out.put("promql", promql);
        out.put("error", error);
        return out;
    }

    public Map<String, Object> findPublishedMapping(String code, String componentType) {
        List<Map<String, Object>> rows = jdbc.query(
                "SELECT * FROM metric_mappings WHERE target_metric_code=? AND status=? "
                        + "AND component_type IN (?, '*') "
                        + "ORDER BY priority ASC, CASE WHEN component_type=? THEN 0 ELSE 1 END, version DESC, id DESC LIMIT 1",
                this::mapRow, code, STATUS_PUBLISHED, componentType, componentType);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<Map<String, Object>> findPublishedByIds(List<Long> ids) {
        return findByIds(ids).stream()
                .filter(r -> STATUS_PUBLISHED.equals(r.get("status"))).toList();
    }

    public List<Map<String, Object>> findByIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(", ", ids.stream().map(i -> "?").toList());
        List<Object> args = new ArrayList<>(ids);
        List<Map<String, Object>> rows = jdbc.query(
                "SELECT * FROM metric_mappings WHERE id IN (" + placeholders + ")",
                this::mapRow, args.toArray());
        Map<Long, Map<String, Object>> byId = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            byId.put(((Number) r.get("id")).longValue(), r);
        }
        List<Map<String, Object>> ordered = new ArrayList<>();
        for (Long id : ids) {
            Map<String, Object> r = byId.get(id);
            if (r != null) {
                ordered.add(r);
            }
        }
        return ordered;
    }

    public Map<String, Object> transformLabels(Map<String, Object> mapping, Map<String, Object> rawLabels) {
        Map<String, Object> labels = new LinkedHashMap<>();
        if (rawLabels != null) {
            rawLabels.forEach((k, v) -> labels.put(k, v == null ? "" : String.valueOf(v)));
        }
        Map<String, Object> tagMappings = FeatureJson.asMap(mapping.get("tag_mappings"));
        tagMappings.forEach((src, dst) -> {
            if (labels.containsKey(src) && dst != null && !String.valueOf(dst).isBlank()) {
                labels.put(String.valueOf(dst), labels.get(src));
            }
        });
        FeatureJson.asMap(mapping.get("default_labels")).forEach((k, v) -> {
            if (v != null) {
                labels.put(k, String.valueOf(v));
            }
        });
        return labels;
    }

    public String effectivePromql(Map<String, Object> mapping, Map<String, String> selectorMatchers) {
        String template = FeatureJson.string(mapping.get("promql_template"), "").trim();
        String source = FeatureJson.string(mapping.get("source_metric"), "").trim();
        String selector = FeatureJson.labelMatchers(selectorMatchers == null ? Map.of() : selectorMatchers);
        String expr;
        if (!template.isEmpty()) {
            expr = template.replace("{source}", source)
                    .replace("{selector}", selector.isEmpty() ? "{}" : "{" + selector + "}")
                    .replace("{selector,", "{" + selector + ",")
                    .replace(",selector}", "," + selector + "}");
        } else if (!source.isEmpty()) {
            if (source.endsWith("_total")) {
                expr = "sum by (instance) (rate(" + source + "{" + selector + "}[5m]))";
            } else {
                expr = source + "{" + selector + "}";
            }
        } else {
            return "";
        }
        expr = expr.replace("{,", "{").replace(",}", "}").replace(",,", ",")
                .replace("{}", "");
        return expr;
    }

    private Map<String, Object> normalize(Map<String, Object> body, String fixedKey) {
        String key = fixedKey != null ? fixedKey : FeatureJson.string(body.get("mapping_key"), "").trim();
        if (key.isEmpty() || key.length() > 128 || !key.matches("[A-Za-z0-9._-]+")) {
            throw FeatureException.badRequest("mapping_key is required and must match [A-Za-z0-9._-]{1,128}");
        }
        String componentRaw = FeatureJson.string(body.get("component_type"), "*").trim();
        String component = "*".equals(componentRaw) || componentRaw.isEmpty()
                ? "*" : ComponentTypes.normalize(componentRaw);
        if (component == null) {
            throw FeatureException.badRequest("Invalid component_type: " + componentRaw);
        }
        String code = FeatureJson.string(body.get("target_metric_code"), "").trim();
        if (code.isEmpty()) {
            throw FeatureException.badRequest("target_metric_code must not be empty");
        }
        if (!catalog.contains(code)) {
            throw FeatureException.badRequest("target_metric_code is not in metric code catalog: " + code);
        }
        String sourceMetric = FeatureJson.string(body.get("source_metric"), "").trim();
        String pattern = FeatureJson.string(body.get("source_pattern"), "").trim();
        if (pattern.length() > 512) {
            throw FeatureException.badRequest("source_pattern must be <= 512 characters");
        }
        if (!pattern.isEmpty()) {
            try {
                Pattern.compile(pattern);
            } catch (PatternSyntaxException ex) {
                throw FeatureException.badRequest("Invalid source_pattern regex: " + ex.getMessage());
            }
        }
        String promql = FeatureJson.string(body.get("promql_template"), "").trim();
        validatePromqlTemplate(promql);
        if (sourceMetric.isEmpty() && promql.isEmpty()) {
            throw FeatureException.badRequest("Either source_metric or promql_template must be provided");
        }
        if (sourceMetric.length() > 256) {
            throw FeatureException.badRequest("source_metric must be <= 256 characters");
        }
        double multiplier = parseFinite(body.get("value_multiplier"), 1.0, "value_multiplier");
        double offset = parseFinite(body.get("value_offset"), 0.0, "value_offset");
        String unit = FeatureJson.string(body.get("unit"), "").trim();
        if (unit.isEmpty()) {
            unit = catalog.unitOf(code, "count");
        }
        int priority = FeatureJson.integer(body.get("priority"), 100);
        Map<String, Object> tags = stringMap(body.get("tag_mappings"), "tag_mappings");
        Map<String, Object> defaults = stringMap(body.get("default_labels"), "default_labels");

        Map<String, Object> norm = new LinkedHashMap<>();
        norm.put("mapping_key", key);
        norm.put("component_type", component);
        norm.put("target_metric_code", code);
        norm.put("source_metric", sourceMetric);
        norm.put("source_pattern", pattern);
        norm.put("promql_template", promql);
        norm.put("unit", unit);
        norm.put("value_multiplier", multiplier);
        norm.put("value_offset", offset);
        norm.put("tag_mappings", tags);
        norm.put("default_labels", defaults);
        norm.put("priority", priority);
        norm.put("description", FeatureJson.string(body.get("description"), ""));
        return norm;
    }

    public void validatePromqlTemplate(String promql) {
        if (promql == null || promql.isEmpty()) {
            return;
        }
        if (promql.length() > 2000) {
            throw FeatureException.badRequest("promql_template length must be <= 2000");
        }
        if (promql.contains("\n") || promql.contains("\r") || promql.contains(";")) {
            throw FeatureException.badRequest("promql_template must be single-line without newlines or ';'");
        }
        int depth = 0;
        for (int i = 0; i < promql.length(); i++) {
            char ch = promql.charAt(i);
            if (ch == '{') {
                depth++;
            } else if (ch == '}') {
                depth--;
                if (depth < 0) {
                    throw FeatureException.badRequest("promql_template has unbalanced braces '}'");
                }
            }
        }
        if (depth != 0) {
            throw FeatureException.badRequest("promql_template has unbalanced braces");
        }
        boolean hasSelector = promql.contains("{selector}") || promql.contains("{selector,") || promql.contains(",selector}");
        if (!promql.contains("{source}") && !hasSelector) {
            throw FeatureException.badRequest("promql_template must contain {source} or {selector} placeholder");
        }
    }

    private double parseFinite(Object value, double fallback, String field) {
        double d = fallback;
        if (value != null && !String.valueOf(value).isBlank()) {
            try {
                d = value instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(value));
            } catch (NumberFormatException ex) {
                throw FeatureException.badRequest(field + " must be a number");
            }
        }
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            throw FeatureException.badRequest(field + " must be finite (not NaN or Infinity)");
        }
        return d;
    }

    private Map<String, Object> stringMap(Object raw, String field) {
        if (raw == null) {
            return new LinkedHashMap<>();
        }
        if (!(raw instanceof Map<?, ?>) && !(raw instanceof com.fasterxml.jackson.databind.JsonNode)) {
            throw FeatureException.badRequest(field + " must be an object");
        }
        Map<String, Object> src = FeatureJson.asMap(raw);
        Map<String, Object> out = new LinkedHashMap<>();
        src.forEach((k, v) -> out.put(k, v == null ? "" : String.valueOf(v)));
        return out;
    }

    private String digestOf(Map<String, Object> norm) {
        return FeatureJson.digest(norm);
    }

    private Map<String, Object> mapRow(ResultSet rs, int rowNum) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getLong("id"));
        row.put("mapping_key", rs.getString("mapping_key"));
        row.put("version", rs.getInt("version"));
        row.put("component_type", rs.getString("component_type"));
        row.put("target_metric_code", rs.getString("target_metric_code"));
        row.put("source_metric", rs.getString("source_metric"));
        row.put("source_pattern", rs.getString("source_pattern"));
        row.put("promql_template", rs.getString("promql_template"));
        row.put("unit", rs.getString("unit"));
        row.put("value_multiplier", rs.getDouble("value_multiplier"));
        row.put("value_offset", rs.getDouble("value_offset"));
        row.put("tag_mappings_json", rs.getString("tag_mappings"));
        row.put("default_labels_json", rs.getString("default_labels"));
        row.put("priority", rs.getInt("priority"));
        row.put("status", rs.getString("status"));
        row.put("description", rs.getString("description"));
        row.put("digest", rs.getString("digest"));
        long created = rs.getLong("created_at_ms");
        row.put("created_at_ms", created);
        long published = rs.getLong("published_at_ms");
        row.put("published_at_ms", rs.wasNull() ? null : published);
        return row;
    }

    public Map<String, Object> toView(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.get("id"));
        out.put("mapping_key", row.get("mapping_key"));
        out.put("version", row.get("version"));
        out.put("component_type", row.get("component_type"));
        out.put("target_metric_code", row.get("target_metric_code"));
        out.put("source_metric", row.get("source_metric"));
        out.put("source_pattern", row.get("source_pattern"));
        out.put("promql_template", row.get("promql_template"));
        out.put("unit", row.get("unit"));
        out.put("value_multiplier", row.get("value_multiplier"));
        out.put("value_offset", row.get("value_offset"));
        out.put("tag_mappings", FeatureJson.map((String) row.get("tag_mappings_json")));
        out.put("default_labels", FeatureJson.map((String) row.get("default_labels_json")));
        out.put("priority", row.get("priority"));
        out.put("status", row.get("status"));
        out.put("description", row.get("description"));
        out.put("digest", row.get("digest"));
        out.put("created_at", FeatureJson.iso((Long) row.get("created_at_ms")));
        out.put("published_at", FeatureJson.iso((Long) row.get("published_at_ms")));
        return out;
    }

    private String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }
}
