package com.kubepilot.server.f1;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.kubepilot.server.client.CollectorClient;
import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.observability.FeatureAudit;
import com.kubepilot.server.observability.FeatureJson;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

@Service
public class TemplateService {
    public static final String STATUS_DRAFT = "DRAFT";
    public static final String STATUS_PUBLISHED = "PUBLISHED";
    public static final String RESOURCE_TYPE = "metric_template";

    private final JdbcTemplate jdbc;
    private final MappingService mappingService;
    private final MetricCodeCatalog catalog;
    private final TemplateResourceRenderer renderer;
    private final CollectorClient collectorClient;
    private final FeatureAudit audit;

    public TemplateService(JdbcTemplate jdbc, MappingService mappingService, MetricCodeCatalog catalog,
                           TemplateResourceRenderer renderer, CollectorClient collectorClient,
                           FeatureAudit audit) {
        this.jdbc = jdbc;
        this.mappingService = mappingService;
        this.catalog = catalog;
        this.renderer = renderer;
        this.collectorClient = collectorClient;
        this.audit = audit;
    }

    public Map<String, Object> list(String componentType, String status) {
        StringBuilder sql = new StringBuilder("SELECT * FROM metric_templates WHERE 1=1");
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
        sql.append(" ORDER BY template_key ASC, version DESC, id DESC");
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : jdbc.query(sql.toString(), this::mapRow, args.toArray())) {
            items.add(toView(row));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        return out;
    }

    public Map<String, Object> getRow(long id) {
        List<Map<String, Object>> rows = jdbc.query("SELECT * FROM metric_templates WHERE id = ?",
                this::mapRow, id);
        if (rows.isEmpty()) {
            throw FeatureException.notFound("Template not found: " + id);
        }
        return rows.get(0);
    }

    public Map<String, Object> getViewById(long id) {
        return toView(getRow(id));
    }

    public Map<String, Object> get(long id) {
        Map<String, Object> view = toView(getRow(id));
        return view;
    }

    public Map<String, Object> create(Map<String, Object> body) {
        String component = ComponentTypes.require(FeatureJson.string(body.get("component_type"), null));
        String templateKey = FeatureJson.string(body.get("template_key"), "").trim();
        if (templateKey.isEmpty()) {
            templateKey = "custom-" + component + "-" + UUID.randomUUID().toString().substring(0, 8);
        }
        validateKey(templateKey);
        int version = resolveNextVersion(templateKey, body.get("version"));
        String name = FeatureJson.string(body.get("name"), ComponentTypes.displayName(component)).trim();
        if (name.isEmpty()) {
            name = ComponentTypes.displayName(component);
        }
        boolean allowUnmapped = FeatureJson.bool(body.get("allow_unmapped"), false);
        List<String> metrics = cleanMetrics(body.get("metrics"));
        Map<String, Object> params = new LinkedHashMap<>(FeatureJson.asMap(body.get("params")));
        List<Long> mappingIds = cleanIds(body.get("mapping_ids"));

        long now = System.currentTimeMillis();
        Map<String, Object> renderedPreview = renderer.render(component, metrics, mappingIds, params, null);
        Map<String, Object> contentDigestBasis = contentBasis(component, metrics, params, mappingIds, allowUnmapped);
        String digest = FeatureJson.digest(contentDigestBasis);

        long id = insertRow(templateKey, version, component, name,
                FeatureJson.string(body.get("description"), ""), STATUS_DRAFT,
                FeatureJson.bool(body.get("builtin"), false), allowUnmapped,
                metrics, params, mappingIds, renderedPreview, digest, now, null);

        if (FeatureJson.bool(body.get("publish"), false)) {
            return publish(id);
        }
        return get(id);
    }

    public Map<String, Object> update(long id, Map<String, Object> body) {
        Map<String, Object> row = getRow(id);
        if (!STATUS_DRAFT.equals(row.get("status"))) {
            throw FeatureException.conflict("Published template is immutable; use POST /templates/{id}/drafts to create a new draft version");
        }
        Map<String, Object> current = toView(row);
        String component = body.containsKey("component_type")
                ? ComponentTypes.require(FeatureJson.string(body.get("component_type"), null))
                : (String) current.get("component_type");
        String name = body.containsKey("name") ? FeatureJson.string(body.get("name"), "").trim()
                : (String) current.get("name");
        String description = body.containsKey("description")
                ? FeatureJson.string(body.get("description"), "") : (String) current.get("description");
        boolean allowUnmapped = body.containsKey("allow_unmapped")
                ? FeatureJson.bool(body.get("allow_unmapped"), false) : (Boolean) current.get("allow_unmapped");
        List<String> metrics = body.containsKey("metrics")
                ? cleanMetrics(body.get("metrics")) : FeatureJson.stringList(current.get("metrics"));
        Map<String, Object> params = body.containsKey("params")
                ? new LinkedHashMap<>(FeatureJson.asMap(body.get("params")))
                : new LinkedHashMap<>(FeatureJson.asMap(current.get("params")));
        List<Long> mappingIds = body.containsKey("mapping_ids")
                ? cleanIds(body.get("mapping_ids"))
                : cleanIds(current.get("mapping_ids"));

        Map<String, Object> renderedPreview = renderer.render(component, metrics, mappingIds, params, null);
        String digest = FeatureJson.digest(contentBasis(component, metrics, params, mappingIds, allowUnmapped));
        jdbc.update("UPDATE metric_templates SET component_type=?, name=?, description=?, allow_unmapped=?, "
                        + "metrics_json=?, params_json=?, mapping_ids_json=?, rendered_json=?, digest=? WHERE id=?",
                component, name, description, allowUnmapped,
                FeatureJson.json(metrics), FeatureJson.json(params), FeatureJson.json(mappingIds),
                FeatureJson.json(renderedPreview), digest, id);
        return get(id);
    }

    public Map<String, Object> createDraft(long sourceId, Map<String, Object> body) {
        Map<String, Object> sourceRow = getRow(sourceId);
        Map<String, Object> src = toView(sourceRow);
        Map<String, Object> overrides = body == null ? Map.of() : body;

        String key = FeatureJson.string(overrides.get("template_key"),
                (String) src.get("template_key")).trim();
        if (!key.equals(src.get("template_key"))) {
            validateKey(key);
        }
        String component = overrides.containsKey("component_type")
                ? ComponentTypes.require(FeatureJson.string(overrides.get("component_type"), null))
                : (String) src.get("component_type");
        int version = resolveNextVersion(key, overrides.get("version"));
        String name = overrides.containsKey("name") ? FeatureJson.string(overrides.get("name"), "")
                : (String) src.get("name");
        String description = overrides.containsKey("description")
                ? FeatureJson.string(overrides.get("description"), "") : (String) src.get("description");
        boolean allowUnmapped = overrides.containsKey("allow_unmapped")
                ? FeatureJson.bool(overrides.get("allow_unmapped"), false)
                : (Boolean) src.get("allow_unmapped");
        List<String> metrics = overrides.containsKey("metrics")
                ? cleanMetrics(overrides.get("metrics")) : FeatureJson.stringList(src.get("metrics"));
        Map<String, Object> params = overrides.containsKey("params")
                ? new LinkedHashMap<>(FeatureJson.asMap(overrides.get("params")))
                : new LinkedHashMap<>(FeatureJson.asMap(src.get("params")));
        List<Long> mappingIds = overrides.containsKey("mapping_ids")
                ? cleanIds(overrides.get("mapping_ids")) : cleanIds(src.get("mapping_ids"));

        long now = System.currentTimeMillis();
        Map<String, Object> renderedPreview = renderer.render(component, metrics, mappingIds, params, null);
        String digest = FeatureJson.digest(contentBasis(component, metrics, params, mappingIds, allowUnmapped));
        long id = insertRow(key, version, component, name, description, STATUS_DRAFT, false, allowUnmapped,
                metrics, params, mappingIds, renderedPreview, digest, now, null);
        return get(id);
    }

    public Map<String, Object> publish(long id) {
        Map<String, Object> row = getRow(id);
        if (STATUS_PUBLISHED.equals(row.get("status"))) {
            return toView(row);
        }
        String component = ComponentTypes.require(FeatureJson.string(row.get("component_type"), null));
        List<String> metrics = FeatureJson.stringList(FeatureJson.list((String) row.get("metrics_json")));
        if (metrics.isEmpty()) {
            throw FeatureException.badRequest("Template metrics must not be empty for publish");
        }
        for (String code : metrics) {
            if (!catalog.contains(code)) {
                throw FeatureException.badRequest("Metric code not found in metric-codes catalog: " + code);
            }
        }
        Map<String, Object> params = FeatureJson.map((String) row.get("params_json"));
        List<Long> mappingIds = new ArrayList<>();
        for (Object o : FeatureJson.list((String) row.get("mapping_ids_json"))) {
            long mid = FeatureJson.longValue(o, 0L);
            if (mid > 0) {
                mappingIds.add(mid);
            }
        }
        boolean allowUnmapped = Boolean.TRUE.equals(row.get("allow_unmapped"));
        Map<String, Object> rendered = renderer.render(component, metrics, mappingIds, params, null);
        List<String> uncovered = new ArrayList<>();
        for (Object o : (List<?>) rendered.get("uncovered_metrics")) {
            uncovered.add(String.valueOf(o));
        }
        if (!uncovered.isEmpty() && !allowUnmapped) {
            throw FeatureException.badRequest("Template has unmapped metrics " + uncovered
                    + "; create and publish mappings first or set allow_unmapped=true");
        }
        long now = System.currentTimeMillis();
        String digest = (String) rendered.get("digest");
        jdbc.update("UPDATE metric_templates SET status=?, rendered_json=?, digest=?, published_at_ms=? WHERE id=?",
                STATUS_PUBLISHED, FeatureJson.json(rendered), digest, now, id);
        Map<String, Object> view = get(id);
        audit.success("PUBLISH", RESOURCE_TYPE, (String) view.get("template_key"), null,
                Map.of("id", id), Map.of("id", id, "version", view.get("version"), "digest", digest));
        return view;
    }

    public Map<String, Object> preview(Map<String, Object> body) {
        Map<String, Object> source;
        if (body.get("template_id") != null) {
            source = toView(getRow(FeatureJson.longValue(body.get("template_id"), 0L)));
        } else {
            source = body;
        }
        String componentRaw = FeatureJson.string(body.containsKey("component_type")
                ? body.get("component_type") : source.get("component_type"), null);
        String component = ComponentTypes.require(componentRaw);
        List<String> metrics = cleanMetrics(body.containsKey("metrics")
                ? body.get("metrics") : source.get("metrics"));
        Map<String, Object> baseParams = new LinkedHashMap<>(FeatureJson.asMap(
                body.containsKey("params") ? body.get("params") : source.get("params")));
        Map<String, Object> paramsOverride = FeatureJson.asMap(body.get("params_override"));
        Map<String, Object> mergedParams = renderer.mergeParams(component, baseParams, paramsOverride);
        List<Long> mappingIds = body.containsKey("mapping_ids")
                ? cleanIds(body.get("mapping_ids")) : cleanIds(source.get("mapping_ids"));
        boolean allowUnmapped = FeatureJson.bool(
                body.containsKey("allow_unmapped") ? body.get("allow_unmapped") : source.get("allow_unmapped"),
                false);

        List<String> unknownCodes = new ArrayList<>();
        for (String code : metrics) {
            if (!catalog.contains(code)) {
                unknownCodes.add(code);
            }
        }

        Map<String, Object> rendered = renderer.render(component, metrics, mappingIds, mergedParams, null);
        List<String> warnings = new ArrayList<>();
        for (Object w : (List<?>) rendered.get("warnings")) {
            warnings.add(String.valueOf(w));
        }
        for (String unknown : unknownCodes) {
            warnings.add("Unknown metric code (not in catalog): " + unknown);
        }
        boolean valid = unknownCodes.isEmpty()
                && (allowUnmapped || ((List<?>) rendered.get("uncovered_metrics")).isEmpty());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("valid", valid);
        out.put("component_type", component);
        out.put("coverage", rendered.get("coverage"));
        out.put("uncovered_metrics", rendered.get("uncovered_metrics"));
        out.put("promql", rendered.get("promql"));
        out.put("scrape_configs", rendered.get("scrape_configs"));
        out.put("resources", rendered.get("resources"));
        out.put("digest", rendered.get("digest"));
        out.put("warnings", warnings);

        boolean dryRun = FeatureJson.bool(body.get("apply_dry_run"), false);
        if (dryRun) {
            try {
                JsonNode resp = collectorClient.post("/internal/v1/observability/resources/apply",
                        Map.of("resources", rendered.get("resources"), "dry_run", true));
                out.put("dry_run_results", FeatureJson.asMap(resp));
            } catch (Exception ex) {
                String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                warnings.add("Dry-run apply failed via collector: " + msg);
                Map<String, Object> dryResult = new LinkedHashMap<>();
                dryResult.put("ok", false);
                dryResult.put("dry_run", true);
                dryResult.put("error", msg);
                out.put("dry_run_results", dryResult);
            }
        }
        return out;
    }

    public Map<String, Object> previewById(long id) {
        return preview(Map.of("template_id", id));
    }

    public Map<String, Object> exportTemplate(long id) {
        Map<String, Object> view = get(id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("template_key", view.get("template_key"));
        out.put("version", view.get("version"));
        out.put("name", view.get("name"));
        out.put("description", view.get("description"));
        out.put("component_type", view.get("component_type"));
        out.put("allow_unmapped", view.get("allow_unmapped"));
        out.put("metrics", view.get("metrics"));
        out.put("params", view.get("params"));
        out.put("mapping_ids", view.get("mapping_ids"));
        out.put("digest", view.get("digest"));
        return out;
    }

    public Map<String, Object> importTemplate(Map<String, Object> body) {
        if (body == null || body.get("component_type") == null) {
            throw FeatureException.badRequest("Import payload must contain component_type and template fields");
        }
        Map<String, Object> payload = new LinkedHashMap<>(body);
        payload.put("publish", false);
        payload.put("builtin", false);
        payload.remove("version");
        return create(payload);
    }

    public int seedDefaults() {
        int created = 0;
        for (F1Seeds.SeedMapping sm : F1Seeds.mappings()) {
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM metric_mappings WHERE mapping_key = ?",
                    Integer.class, sm.mappingKey());
            if (count != null && count > 0) {
                continue;
            }
            try {
                Map<String, Object> createdMap = mappingService.create(F1Seeds.mappingBody(sm));
                mappingService.publish(FeatureJson.longValue(createdMap.get("id"), 0L));
                created++;
            } catch (DuplicateKeyException ignored) {
                // 多实例并发 seed 容忍唯一约束冲突
            }
        }
        for (F1Seeds.SeedTemplate st : F1Seeds.templates()) {
            Integer publishedCount = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM metric_templates WHERE template_key = ? AND status = ?",
                    Integer.class, st.templateKey(), STATUS_PUBLISHED);
            if (publishedCount != null && publishedCount > 0) {
                continue;
            }
            try {
                long now = System.currentTimeMillis();
                List<String> metrics = st.metrics();
                Map<String, Object> params = renderer.defaultParams(st.componentType());
                Map<String, Object> rendered = renderer.render(st.componentType(), metrics,
                        List.of(), params, null);
                long id = insertRow(st.templateKey(), 1, st.componentType(), st.name(), st.description(),
                        STATUS_PUBLISHED, true, false, metrics, params, List.of(), rendered,
                        (String) rendered.get("digest"), now, now);
                jdbc.update("UPDATE metric_templates SET status=? WHERE id=?", STATUS_PUBLISHED, id);
            } catch (DuplicateKeyException ignored) {
                // 并发启动唯一约束冲突时忽略
            }
        }
        return created;
    }

    private long insertRow(String key, int version, String component, String name, String description,
                           String status, boolean builtin, boolean allowUnmapped, List<String> metrics,
                           Map<String, Object> params, List<Long> mappingIds, Map<String, Object> rendered,
                           String digest, long createdAtMs, Long publishedAtMs) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            var ps = con.prepareStatement(
                    "INSERT INTO metric_templates (template_key, version, component_type, name, description, "
                            + "status, builtin, allow_unmapped, metrics_json, params_json, mapping_ids_json, "
                            + "rendered_json, digest, created_by, created_at_ms, published_at_ms) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", new String[]{"id"});
            ps.setString(1, key);
            ps.setInt(2, version);
            ps.setString(3, component);
            ps.setString(4, name);
            ps.setString(5, description == null ? "" : description);
            ps.setString(6, status);
            ps.setBoolean(7, builtin);
            ps.setBoolean(8, allowUnmapped);
            ps.setString(9, FeatureJson.json(metrics));
            ps.setString(10, FeatureJson.json(params));
            ps.setString(11, FeatureJson.json(mappingIds));
            ps.setString(12, FeatureJson.json(rendered));
            ps.setString(13, digest);
            ps.setString(14, "local-dev");
            ps.setLong(15, createdAtMs);
            if (publishedAtMs == null) {
                ps.setNull(16, Types.BIGINT);
            } else {
                ps.setLong(16, publishedAtMs);
            }
            return ps;
        }, kh);
        Number id = kh.getKey();
        if (id != null) {
            return id.longValue();
        }
        Long found = jdbc.queryForObject("SELECT id FROM metric_templates WHERE template_key=? AND version=?",
                Long.class, key, version);
        return found == null ? 0 : found;
    }

    private Map<String, Object> contentBasis(String component, List<String> metrics,
                                             Map<String, Object> params, List<Long> mappingIds,
                                             boolean allowUnmapped) {
        Map<String, Object> basis = new LinkedHashMap<>();
        basis.put("component_type", component);
        basis.put("metrics", metrics);
        basis.put("params", params);
        basis.put("mapping_ids", mappingIds);
        basis.put("allow_unmapped", allowUnmapped);
        return basis;
    }

    private int resolveNextVersion(String key, Object requested) {
        if (requested != null && !String.valueOf(requested).isBlank()) {
            int v = FeatureJson.integer(requested, 1);
            if (v < 1) {
                throw FeatureException.badRequest("version must be >= 1");
            }
            return v;
        }
        Integer max = jdbc.queryForObject("SELECT COALESCE(MAX(version), 0) FROM metric_templates WHERE template_key=?",
                Integer.class, key);
        return (max == null ? 0 : max) + 1;
    }

    private void validateKey(String key) {
        if (key == null || key.isEmpty() || key.length() > 128 || !key.matches("[A-Za-z0-9._-]+")) {
            throw FeatureException.badRequest("template_key must match [A-Za-z0-9._-]{1,128}");
        }
    }

    private List<String> cleanMetrics(Object raw) {
        List<String> out = new ArrayList<>();
        for (Object item : FeatureJson.asList(raw)) {
            if (item != null && !String.valueOf(item).isBlank()) {
                out.add(String.valueOf(item).trim());
            }
        }
        return out;
    }

    private List<Long> cleanIds(Object raw) {
        List<Long> out = new ArrayList<>();
        for (Object item : FeatureJson.asList(raw)) {
            long id = FeatureJson.longValue(item, 0L);
            if (id > 0) {
                out.add(id);
            }
        }
        return out;
    }

    private Map<String, Object> mapRow(ResultSet rs, int rowNum) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getLong("id"));
        row.put("template_key", rs.getString("template_key"));
        row.put("version", rs.getInt("version"));
        row.put("component_type", rs.getString("component_type"));
        row.put("name", rs.getString("name"));
        row.put("description", rs.getString("description"));
        row.put("status", rs.getString("status"));
        row.put("builtin", rs.getBoolean("builtin"));
        row.put("allow_unmapped", rs.getBoolean("allow_unmapped"));
        row.put("metrics_json", rs.getString("metrics_json"));
        row.put("params_json", rs.getString("params_json"));
        row.put("mapping_ids_json", rs.getString("mapping_ids_json"));
        row.put("rendered_json", rs.getString("rendered_json"));
        row.put("digest", rs.getString("digest"));
        row.put("created_at_ms", rs.getLong("created_at_ms"));
        long pub = rs.getLong("published_at_ms");
        row.put("published_at_ms", rs.wasNull() ? null : pub);
        return row;
    }

    public Map<String, Object> toView(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.get("id"));
        out.put("template_key", row.get("template_key"));
        out.put("version", row.get("version"));
        out.put("component_type", row.get("component_type"));
        out.put("name", row.get("name"));
        out.put("description", row.get("description"));
        out.put("status", row.get("status"));
        out.put("builtin", row.get("builtin"));
        out.put("allow_unmapped", row.get("allow_unmapped"));
        out.put("metrics", FeatureJson.list((String) row.get("metrics_json")));
        out.put("params", FeatureJson.map((String) row.get("params_json")));
        out.put("mapping_ids", FeatureJson.list((String) row.get("mapping_ids_json")));
        out.put("rendered", FeatureJson.map((String) row.get("rendered_json")));
        out.put("digest", row.get("digest"));
        out.put("created_at", FeatureJson.iso((Long) row.get("created_at_ms")));
        out.put("published_at", FeatureJson.iso((Long) row.get("published_at_ms")));
        return out;
    }
}
