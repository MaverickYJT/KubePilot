package com.kubepilot.server.f1;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.JsonNode;
import com.kubepilot.server.client.CollectorClient;
import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.error.KubernetesRequestException;
import com.kubepilot.server.error.KubernetesUnavailableException;
import com.kubepilot.server.integration.PrometheusClient;
import com.kubepilot.server.observability.FeatureAudit;
import com.kubepilot.server.observability.FeatureJson;
import com.kubepilot.server.observability.ObservabilityProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class BindingService {
    private static final Logger log = LoggerFactory.getLogger(BindingService.class);
    private static final String APPLY_PATH = "/internal/v1/observability/resources/apply";
    private static final String DELETE_PATH = "/internal/v1/observability/resources/delete";
    private static final String RESOURCES_PATH = "/internal/v1/observability/resources";
    private static final String RESOURCE_TYPE = "metric_template";

    private final JdbcTemplate jdbc;
    private final TemplateService templateService;
    private final TemplateResourceRenderer renderer;
    private final CollectorClient collectorClient;
    private final PrometheusClient prometheusClient;
    private final ObservabilityProperties properties;
    private final FeatureAudit audit;
    private final AtomicBoolean reconcileRunning = new AtomicBoolean(false);

    public BindingService(JdbcTemplate jdbc, TemplateService templateService,
                          TemplateResourceRenderer renderer, CollectorClient collectorClient,
                          PrometheusClient prometheusClient, ObservabilityProperties properties,
                          FeatureAudit audit) {
        this.jdbc = jdbc;
        this.templateService = templateService;
        this.renderer = renderer;
        this.collectorClient = collectorClient;
        this.prometheusClient = prometheusClient;
        this.properties = properties;
        this.audit = audit;
    }

    public Map<String, Object> bind(long templateId, Map<String, Object> body) {
        Map<String, Object> template = templateService.getViewById(templateId);
        if (!"PUBLISHED".equals(template.get("status"))) {
            throw FeatureException.conflict("Only PUBLISHED templates can be bound");
        }
        String clusterId = resolveClusterId(body == null ? null : body.get("cluster_id"));
        Map<String, Object> paramsOverride = body == null ? Map.of() : FeatureJson.asMap(body.get("params_override"));
        return applyAndBind(template, clusterId, paramsOverride, "BIND", "BIND", null, null);
    }

    private Map<String, Object> applyAndBind(Map<String, Object> template, String clusterId,
                                             Map<String, Object> paramsOverride, String auditAction,
                                             String triggerType, Long forcedPreviousTemplateId,
                                             Map<String, Object> fixedBindingRow) {
        String componentType = (String) template.get("component_type");
        Map<String, Object> rendered = renderer.renderForBinding(template, paramsOverride, componentType);
        List<Map<String, Object>> expectedResources = new ArrayList<>();
        for (Object r : (List<?>) rendered.get("resources")) {
            expectedResources.add(FeatureJson.asMap(r));
        }
        String expectedDigest = String.valueOf(rendered.get("digest"));
        long startedAt = System.currentTimeMillis();

        Map<String, Object> existing = findRow(clusterId, componentType);
        Long previousTemplateId;
        if (forcedPreviousTemplateId != null) {
            previousTemplateId = forcedPreviousTemplateId;
        } else if (existing != null && ((Number) existing.get("template_id")).longValue() != ((Number) template.get("id")).longValue()) {
            previousTemplateId = ((Number) existing.get("template_id")).longValue();
        } else {
            previousTemplateId = existing == null ? null : (Long) existing.get("previous_template_id");
        }

        Map<String, Object> requestPayload = Map.of("template_id", template.get("id"),
                "cluster_id", clusterId, "component_type", componentType);
        try {
            JsonNode applyResp = collectorClient.post(APPLY_PATH,
                    Map.of("resources", expectedResources, "dry_run", false));

            // 清理该绑定旧快照中不再需要的自有托管资源（绝不触碰未出现在旧快照中的资源）
            int deletedOld = 0;
            if (existing != null) {
                List<Map<String, Object>> oldResources = parseResources((String) existing.get("resources_json"));
                List<Map<String, Object>> staleItems = new ArrayList<>();
                Set<String> expectedKeys = keysOf(expectedResources);
                for (Map<String, Object> old : oldResources) {
                    if (!expectedKeys.contains(resourceKey(old)) && isOwnedManaged(old)) {
                        staleItems.add(refOf(old));
                    }
                }
                if (!staleItems.isEmpty()) {
                    try {
                        collectorClient.post(DELETE_PATH, Map.of("items", staleItems));
                        deletedOld = staleItems.size();
                    } catch (Exception ex) {
                        log.warn("Cleanup of stale managed resources failed: {}", ex.getMessage());
                    }
                }
            }

            long now = System.currentTimeMillis();
            upsertBindingRow(existing, clusterId, componentType, template, previousTemplateId,
                    "BOUND", expectedDigest, expectedDigest, expectedResources, paramsOverride,
                    true, "", now, now);

            Map<String, Object> binding = getByClusterAndComponent(clusterId, componentType);
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("template_id", template.get("id"));
            details.put("template_version", template.get("version"));
            details.put("apply_response", FeatureJson.asMap(applyResp));
            details.put("deleted_stale_count", deletedOld);
            recordSyncRun(((Number) binding.get("id")).longValue(), componentType, triggerType, "SUCCESS",
                    expectedDigest, expectedDigest, details, "", startedAt, now);
            audit.success(auditAction, RESOURCE_TYPE, String.valueOf(template.get("template_key")),
                    properties.getMonitoringNamespace(), requestPayload, Map.of("status", "BOUND", "digest", expectedDigest));

            Map<String, Object> refreshed = refreshHealth(binding);
            refreshed.put("apply_results", FeatureJson.asMap(applyResp));
            return refreshed;
        } catch (Exception ex) {
            long now = System.currentTimeMillis();
            String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            if (existing != null) {
                jdbc.update("UPDATE template_bindings SET status='ERROR', last_error=?, updated_at_ms=? WHERE id=?",
                        msg, now, ((Number) existing.get("id")).longValue());
            } else {
                try {
                    upsertBindingRow(null, clusterId, componentType, template, previousTemplateId,
                            "ERROR", expectedDigest, "", expectedResources, paramsOverride,
                            true, msg, now, now);
                } catch (Exception ignored) {
                }
            }
            recordSyncRun(existing == null ? null : ((Number) existing.get("id")).longValue(),
                    componentType, triggerType, "FAILED", expectedDigest, "", Map.of(), msg, startedAt, now);
            audit.failed(auditAction, RESOURCE_TYPE, String.valueOf(template.get("template_key")),
                    properties.getMonitoringNamespace(), requestPayload, ex.getClass().getSimpleName(), msg);
            if (ex instanceof KubernetesRequestException || ex instanceof KubernetesUnavailableException
                    || ex instanceof FeatureException) {
                throw (RuntimeException) ex;
            }
            throw new FeatureException(502, "apply_failed", "Template apply via collector failed: " + msg);
        }
    }

    public Map<String, Object> list(String clusterId) {
        StringBuilder sql = new StringBuilder("SELECT * FROM template_bindings WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (clusterId != null && !clusterId.isBlank()) {
            sql.append(" AND cluster_id = ?");
            args.add(clusterId);
        }
        sql.append(" ORDER BY component_type ASC, id ASC");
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
        List<Map<String, Object>> rows = jdbc.query("SELECT * FROM template_bindings WHERE id=?",
                this::mapRow, id);
        if (rows.isEmpty()) {
            throw FeatureException.notFound("Binding not found: " + id);
        }
        return rows.get(0);
    }

    public Map<String, Object> get(long id) {
        return toView(getRow(id));
    }

    private Map<String, Object> findRow(String clusterId, String componentType) {
        List<Map<String, Object>> rows = jdbc.query(
                "SELECT * FROM template_bindings WHERE cluster_id=? AND component_type=?",
                this::mapRow, clusterId, componentType);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> getByClusterAndComponent(String clusterId, String componentType) {
        Map<String, Object> row = findRow(clusterId, componentType);
        if (row == null) {
            throw FeatureException.notFound("Binding not found for " + clusterId + "/" + componentType);
        }
        return toView(row);
    }

    public Map<String, Object> diff(long bindingId) {
        Map<String, Object> binding = getRow(bindingId);
        return diffInternal(binding, true);
    }

    private Map<String, Object> diffInternal(Map<String, Object> binding, boolean strictGoError) {
        long id = ((Number) binding.get("id")).longValue();
        String componentType = (String) binding.get("component_type");
        List<Map<String, Object>> expected = parseResources((String) binding.get("resources_json"));
        String monitoringNs = properties.getMonitoringNamespace();

        List<Map<String, Object>> actual;
        try {
            actual = fetchManagedResources(expected, componentType, monitoringNs);
        } catch (Exception ex) {
            if (strictGoError) {
                throw new FeatureException(503, "collector_unavailable",
                        "Failed to list managed resources from collector: " + ex.getMessage());
            }
            throw (RuntimeException) ex;
        }

        Map<String, Map<String, Object>> actualByKey = new LinkedHashMap<>();
        for (Map<String, Object> item : actual) {
            actualByKey.put(resourceKey(item), item);
        }

        List<Map<String, Object>> diffItems = new ArrayList<>();
        Set<String> expectedKeys = new LinkedHashSet<>();
        for (Map<String, Object> exp : expected) {
            String key = resourceKey(exp);
            expectedKeys.add(key);
            String kind = resourceKind(exp);
            String ns = resourceNamespace(exp);
            String name = resourceName(exp);
            Map<String, Object> act = actualByKey.get(key);
            if (act == null) {
                diffItems.add(diffEntry("CREATE", kind, ns, name, "Resource is missing in Kubernetes"));
                continue;
            }
            String expDigestLabel = digestLabel(exp);
            String actDigestLabel = digestLabel(act);
            String mismatchReason = null;
            if (!expDigestLabel.isEmpty() && !actDigestLabel.isEmpty()
                    && !expDigestLabel.equals(actDigestLabel)) {
                mismatchReason = "config-digest label mismatch (expected " + expDigestLabel
                        + ", actual " + actDigestLabel + ")";
            } else if (!expDigestLabel.equals(actDigestLabel) && actDigestLabel.isEmpty()) {
                mismatchReason = "actual resource missing config-digest label";
            }
            if (mismatchReason == null) {
                Map<String, Object> expSpec = FeatureJson.asMap(exp.get("spec"));
                Map<String, Object> actSpec = FeatureJson.asMap(act.get("spec"));
                for (String field : List.of("selector", "namespaceSelector", "endpoints")) {
                    if (expSpec.containsKey(field)
                            && !deepEqualsNormalized(expSpec.get(field), actSpec.get(field))) {
                        mismatchReason = "spec." + field + " differs from desired";
                        break;
                    }
                }
                if (mismatchReason == null && expSpec.containsKey("ports")) {
                    if (!portsEqual(expSpec.get("ports"), actSpec.get("ports"))) {
                        mismatchReason = "spec.ports differs from desired";
                    }
                }
            }
            if (mismatchReason != null) {
                diffItems.add(diffEntry("UPDATE", kind, ns, name, mismatchReason));
            } else {
                diffItems.add(diffEntry("UNCHANGED", kind, ns, name, "Spec and config-digest match"));
            }
        }

        for (Map<String, Object> act : actual) {
            String key = resourceKey(act);
            if (!expectedKeys.contains(key) && belongsToComponent(act, componentType, expected)
                    && isDeletableManaged(act)) {
                diffItems.add(diffEntry("DELETE", resourceKind(act), resourceNamespace(act),
                        resourceName(act), "Extra managed resource not in desired template"));
            }
        }

        boolean drifted = diffItems.stream().anyMatch(d -> !"UNCHANGED".equals(d.get("action")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("binding_id", id);
        out.put("expected_digest", binding.get("expected_digest"));
        out.put("applied_digest", binding.get("applied_digest"));
        out.put("drifted", drifted);
        out.put("diff", diffItems);
        out.put("checked_at", FeatureJson.iso(System.currentTimeMillis()));
        return out;
    }

    public Map<String, Object> sync(long bindingId, Map<String, Object> body) {
        boolean dryRun = body != null && FeatureJson.bool(body.get("dry_run"), false);
        Map<String, Object> binding = getRow(bindingId);
        if (dryRun) {
            return diff(bindingId);
        }
        return reconcileOne(binding, "MANUAL", true);
    }

    private Map<String, Object> reconcileOne(Map<String, Object> binding, String triggerType, boolean throwOnError) {
        long id = ((Number) binding.get("id")).longValue();
        String componentType = (String) binding.get("component_type");
        String templateKey = (String) binding.get("template_key");
        long startedAt = System.currentTimeMillis();
        String expectedDigest = String.valueOf(binding.get("expected_digest"));

        try {
            Map<String, Object> diffResult = diffInternal(binding, false);
            List<Map<String, Object>> expected = parseResources((String) binding.get("resources_json"));
            JsonNode applyResp = null;
            if (!expected.isEmpty()) {
                applyResp = collectorClient.post(APPLY_PATH, Map.of("resources", expected, "dry_run", false));
            }
            List<Map<String, Object>> toDelete = new ArrayList<>();
            for (Object d : (List<?>) diffResult.get("diff")) {
                Map<String, Object> item = FeatureJson.asMap(d);
                if ("DELETE".equals(item.get("action"))) {
                    Map<String, Object> ref = new LinkedHashMap<>();
                    ref.put("kind", item.get("kind"));
                    ref.put("namespace", item.get("namespace"));
                    ref.put("name", item.get("name"));
                    toDelete.add(ref);
                }
            }
            int deletedCount = 0;
            if (!toDelete.isEmpty()) {
                collectorClient.post(DELETE_PATH, Map.of("items", toDelete));
                deletedCount = toDelete.size();
            }
            long now = System.currentTimeMillis();
            jdbc.update("UPDATE template_bindings SET status='BOUND', expected_digest=?, applied_digest=?, "
                            + "last_sync_at_ms=?, last_error='', reconcile_count=reconcile_count+1, updated_at_ms=? WHERE id=?",
                    expectedDigest, expectedDigest, now, now, id);

            Map<String, Object> details = new LinkedHashMap<>();
            details.put("diff", diffResult.get("diff"));
            details.put("deleted_count", deletedCount);
            if (applyResp != null) {
                details.put("apply_response", FeatureJson.asMap(applyResp));
            }
            recordSyncRun(id, componentType, triggerType, "SUCCESS", expectedDigest, expectedDigest,
                    details, "", startedAt, now);
            audit.success("SYNC", RESOURCE_TYPE, templateKey, properties.getMonitoringNamespace(),
                    Map.of("binding_id", id, "trigger_type", triggerType),
                    Map.of("status", "BOUND", "digest", expectedDigest));

            Map<String, Object> refreshed = refreshHealth(getRow(id));
            refreshed.put("diff", diffResult.get("diff"));
            refreshed.put("deleted_count", deletedCount);
            return refreshed;
        } catch (Exception ex) {
            long now = System.currentTimeMillis();
            String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            jdbc.update("UPDATE template_bindings SET status='ERROR', last_error=?, reconcile_count=reconcile_count+1, "
                    + "updated_at_ms=? WHERE id=?", msg, now, id);
            recordSyncRun(id, componentType, triggerType, "FAILED", expectedDigest,
                    String.valueOf(binding.get("applied_digest")), Map.of(), msg, startedAt, now);
            audit.failed("SYNC", RESOURCE_TYPE, templateKey, properties.getMonitoringNamespace(),
                    Map.of("binding_id", id, "trigger_type", triggerType), ex.getClass().getSimpleName(), msg);
            if (throwOnError) {
                if (ex instanceof FeatureException) {
                    throw (FeatureException) ex;
                }
                throw new FeatureException(502, "sync_failed", "Reconcile sync failed: " + msg);
            }
            Map<String, Object> view = get(id);
            view.put("error", msg);
            return view;
        }
    }

    public Map<String, Object> rollback(long bindingId, Map<String, Object> body) {
        Map<String, Object> binding = getRow(bindingId);
        Long targetId = body != null && body.get("template_id") != null
                ? Long.valueOf(FeatureJson.longValue(body.get("template_id"), 0L))
                : (binding.get("previous_template_id") == null ? null
                        : Long.valueOf(((Number) binding.get("previous_template_id")).longValue()));
        if (targetId == null || targetId <= 0) {
            throw FeatureException.notFound("No previous_template_id or target template_id for rollback");
        }
        Map<String, Object> target = templateService.getViewById(targetId);
        if (!"PUBLISHED".equals(target.get("status"))) {
            throw FeatureException.conflict("Rollback target template must be PUBLISHED");
        }
        Map<String, Object> paramsOverride = body != null && body.get("params_override") != null
                ? FeatureJson.asMap(body.get("params_override"))
                : FeatureJson.asMap(binding.get("params_override_json"));
        long currentTemplateId = ((Number) binding.get("template_id")).longValue();
        Map<String, Object> result = applyAndBind(target,
                (String) binding.get("cluster_id"), paramsOverride, "ROLLBACK", "ROLLBACK",
                currentTemplateId, binding);
        return result;
    }

    public Map<String, Object> unbind(long bindingId) {
        Map<String, Object> binding = getRow(bindingId);
        List<Map<String, Object>> expected = parseResources((String) binding.get("resources_json"));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> res : expected) {
            if (isDeletableManaged(res)) {
                items.add(refOf(res));
            }
        }
        long startedAt = System.currentTimeMillis();
        long now = System.currentTimeMillis();
        try {
            if (!items.isEmpty()) {
                collectorClient.post(DELETE_PATH, Map.of("items", items));
            }
            jdbc.update("UPDATE template_bindings SET desired=?, status='UNBOUND', last_sync_at_ms=?, "
                    + "last_error='', updated_at_ms=? WHERE id=?", false, now, now, bindingId);
            recordSyncRun(bindingId, (String) binding.get("component_type"), "UNBIND", "SUCCESS",
                    String.valueOf(binding.get("expected_digest")), String.valueOf(binding.get("applied_digest")),
                    Map.of("deleted_refs", items), "", startedAt, now);
            audit.success("UNBIND", RESOURCE_TYPE, String.valueOf(binding.get("template_key")),
                    properties.getMonitoringNamespace(), Map.of("binding_id", bindingId),
                    Map.of("status", "UNBOUND", "deleted_count", items.size()));
            return get(bindingId);
        } catch (Exception ex) {
            String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            jdbc.update("UPDATE template_bindings SET last_error=?, updated_at_ms=? WHERE id=?", msg, now, bindingId);
            recordSyncRun(bindingId, (String) binding.get("component_type"), "UNBIND", "FAILED",
                    String.valueOf(binding.get("expected_digest")), String.valueOf(binding.get("applied_digest")),
                    Map.of(), msg, startedAt, now);
            audit.failed("UNBIND", RESOURCE_TYPE, String.valueOf(binding.get("template_key")),
                    properties.getMonitoringNamespace(), Map.of("binding_id", bindingId),
                    ex.getClass().getSimpleName(), msg);
            throw new FeatureException(502, "unbind_failed", "Failed to delete managed resources via collector: " + msg);
        }
    }

    public Map<String, Object> reconcileNow(String triggerType) {
        List<Map<String, Object>> rows = jdbc.query(
                "SELECT * FROM template_bindings WHERE desired=? AND status<>'UNBOUND'",
                this::mapRow, true);
        List<Map<String, Object>> results = new ArrayList<>();
        int succeeded = 0;
        int failed = 0;
        for (Map<String, Object> row : rows) {
            try {
                Map<String, Object> res = reconcileOne(row, triggerType, false);
                results.add(res);
                if ("ERROR".equals(res.get("status"))) {
                    failed++;
                } else {
                    succeeded++;
                }
            } catch (Exception ex) {
                failed++;
                log.warn("Reconcile binding {} failed: {}", row.get("id"), ex.getMessage());
            }
        }
        refreshAllHealth();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", rows.size());
        summary.put("succeeded", succeeded);
        summary.put("failed", failed);
        summary.put("items", results);
        return summary;
    }

    @Scheduled(fixedDelayString = "${kubepilot.observability.component-reconcile-interval-ms:30000}")
    public void scheduledReconcile() {
        if (!properties.isReconcileEnabled()) {
            return;
        }
        if (!reconcileRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            reconcileNow("SCHEDULED");
        } catch (Exception ex) {
            log.warn("Scheduled component reconcile failed: {}", ex.getMessage());
        } finally {
            reconcileRunning.set(false);
        }
    }

    private Map<String, Object> refreshHealth(Map<String, Object> bindingRow) {
        long id = ((Number) bindingRow.get("id")).longValue();
        String componentType = (String) bindingRow.get("component_type");
        try {
            TargetHealth th = queryTargetHealth(componentType);
            long now = System.currentTimeMillis();
            String health = th.total == 0 ? "unknown" : (th.up == 0 ? "down" : (th.up < th.total ? "degraded" : "healthy"));
            jdbc.update("UPDATE template_bindings SET health_status=?, heartbeat_at_ms=?, updated_at_ms=? WHERE id=?",
                    health, now, now, id);
        } catch (Exception ex) {
            jdbc.update("UPDATE template_bindings SET health_status='unknown', updated_at_ms=? WHERE id=?",
                    System.currentTimeMillis(), id);
        }
        return get(id);
    }

    private static Map<String, Object> refOf(Map<String, Object> res) {
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("kind", FeatureJson.string(res.get("kind"), ""));
        ref.put("namespace", FeatureJson.string(res.get("namespace"), ""));
        ref.put("name", FeatureJson.string(res.get("name"), ""));
        return ref;
    }

    private void refreshAllHealth() {
        List<Map<String, Object>> rows = jdbc.query(
                "SELECT * FROM template_bindings WHERE desired=? AND status<>'UNBOUND'", this::mapRow, true);
        if (rows.isEmpty()) {
            return;
        }
        Map<String, TargetHealth> byComponent = new LinkedHashMap<>();
        boolean promOk = true;
        try {
            JsonNode data = prometheusClient.getData("/api/v1/targets", Map.of("state", "active"));
            JsonNode active = data == null ? null : data.get("activeTargets");
            List<JsonNode> targets = new ArrayList<>();
            if (active != null && active.isArray()) {
                active.forEach(targets::add);
            }
            for (Map<String, Object> row : rows) {
                String comp = (String) row.get("component_type");
                byComponent.computeIfAbsent(comp, c -> computeTargetHealth(c, targets));
            }
        } catch (Exception ex) {
            promOk = false;
        }
        long now = System.currentTimeMillis();
        for (Map<String, Object> row : rows) {
            long id = ((Number) row.get("id")).longValue();
            String comp = (String) row.get("component_type");
            if (!promOk) {
                jdbc.update("UPDATE template_bindings SET health_status='unknown', updated_at_ms=? WHERE id=?", now, id);
            } else {
                TargetHealth th = byComponent.get(comp);
                String health = th == null || th.total == 0 ? "unknown"
                        : (th.up == 0 ? "down" : (th.up < th.total ? "degraded" : "healthy"));
                jdbc.update("UPDATE template_bindings SET health_status=?, heartbeat_at_ms=?, updated_at_ms=? WHERE id=?",
                        health, now, now, id);
            }
        }
    }

    private TargetHealth queryTargetHealth(String componentType) {
        JsonNode data = prometheusClient.getData("/api/v1/targets", Map.of("state", "active"));
        JsonNode active = data == null ? null : data.get("activeTargets");
        List<JsonNode> targets = new ArrayList<>();
        if (active != null && active.isArray()) {
            active.forEach(targets::add);
        }
        return computeTargetHealth(componentType, targets);
    }

    private TargetHealth computeTargetHealth(String componentType, List<JsonNode> targets) {
        int up = 0;
        int total = 0;
        String shortName = switch (componentType) {
            case ComponentTypes.APISERVER -> "apiserver";
            case ComponentTypes.ETCD -> "etcd";
            case ComponentTypes.SCHEDULER -> "scheduler";
            case ComponentTypes.CONTROLLER_MANAGER -> "controller-manager";
            case ComponentTypes.COREDNS -> "coredns";
            default -> componentType;
        };
        for (JsonNode target : targets) {
            JsonNode labels = target.get("labels");
            JsonNode disc = target.get("discoveredLabels");
            String labelComp = textAt(labels, "kubepilot_io_component_type");
            if (labelComp.isEmpty()) {
                labelComp = textAt(labels, "kubepilot.io/component-type");
            }
            String discComp = textAt(disc, "__meta_kubernetes_service_label_kubepilot_io_component_type");
            String job = textAt(labels, "job");
            boolean match = componentType.equals(labelComp) || componentType.equals(discComp)
                    || (job.contains("kubepilot") && job.contains(shortName));
            if (match) {
                total++;
                if ("up".equalsIgnoreCase(target.path("health").asText(""))) {
                    up++;
                }
            }
        }
        return new TargetHealth(up, total);
    }

    private record TargetHealth(int up, int total) {
    }

    private String textAt(JsonNode node, String field) {
        return node != null && node.get(field) != null ? node.get(field).asText("") : "";
    }

    private void upsertBindingRow(Map<String, Object> existing, String clusterId, String componentType,
                                  Map<String, Object> template, Long previousTemplateId,
                                  String status, String expectedDigest, String appliedDigest,
                                  List<Map<String, Object>> resources, Map<String, Object> paramsOverride,
                                  boolean desired, String lastError, long lastSyncAt, long updatedAt) {
        if (existing == null) {
            long now = System.currentTimeMillis();
            try {
                jdbc.update("INSERT INTO template_bindings (cluster_id, component_type, template_key, "
                                + "template_version, template_id, previous_template_id, status, health_status, "
                                + "expected_digest, applied_digest, resources_json, params_override_json, desired, "
                                + "heartbeat_at_ms, last_sync_at_ms, last_error, reconcile_count, created_at_ms, updated_at_ms) "
                                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        clusterId, componentType, template.get("template_key"), template.get("version"),
                        template.get("id"), previousTemplateId, status, "unknown", expectedDigest, appliedDigest,
                        FeatureJson.json(resources), FeatureJson.json(paramsOverride), desired, null, lastSyncAt,
                        lastError, 0, now, updatedAt);
                return;
            } catch (DuplicateKeyException ex) {
                existing = findRow(clusterId, componentType);
                if (existing == null) {
                    throw ex;
                }
            }
        }
        jdbc.update("UPDATE template_bindings SET template_key=?, template_version=?, template_id=?, "
                        + "previous_template_id=?, status=?, expected_digest=?, applied_digest=?, resources_json=?, "
                        + "params_override_json=?, desired=?, last_sync_at_ms=?, last_error=?, updated_at_ms=? WHERE id=?",
                template.get("template_key"), template.get("version"), template.get("id"), previousTemplateId,
                status, expectedDigest, appliedDigest, FeatureJson.json(resources),
                FeatureJson.json(paramsOverride), desired, lastSyncAt, lastError, updatedAt,
                ((Number) existing.get("id")).longValue());
    }

    private void recordSyncRun(Long bindingId, String componentType, String triggerType, String status,
                               String expectedDigest, String appliedDigest, Map<String, Object> details,
                               String errorMessage, long startedAt, long finishedAt) {
        try {
            jdbc.update("INSERT INTO template_sync_runs (binding_id, component_type, trigger_type, status, "
                            + "expected_digest, applied_digest, details_json, error_message, started_at_ms, finished_at_ms) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?)",
                    bindingId, componentType, triggerType, status,
                    expectedDigest == null ? "" : expectedDigest,
                    appliedDigest == null ? "" : appliedDigest,
                    FeatureJson.json(details), errorMessage == null ? "" : errorMessage,
                    startedAt, finishedAt);
        } catch (Exception ex) {
            log.warn("Failed to record sync run: {}", ex.getMessage());
        }
    }

    public Map<String, Object> syncRuns(String componentType, Integer limit) {
        int lim = limit == null || limit < 1 ? 50 : Math.min(limit, 500);
        String comp = null;
        if (componentType != null && !componentType.isBlank()) {
            comp = ComponentTypes.normalize(componentType);
            if (comp == null) {
                throw FeatureException.badRequest("Invalid component_type: " + componentType);
            }
        }
        String sql = "SELECT * FROM template_sync_runs"
                + (comp == null ? "" : " WHERE component_type=?")
                + " ORDER BY started_at_ms DESC, id DESC LIMIT ?";
        List<Map<String, Object>> items = new ArrayList<>();
        if (comp == null) {
            jdbc.query(sql, this::mapSyncRun, lim).forEach(r -> items.add(toSyncRunView(r)));
        } else {
            jdbc.query(sql, this::mapSyncRun, comp, lim).forEach(r -> items.add(toSyncRunView(r)));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        return out;
    }

    private List<Map<String, Object>> fetchManagedResources(List<Map<String, Object>> expected,
                                                            String componentType,
                                                            String monitoringNs) {
        Set<List<String>> queries = new LinkedHashSet<>();
        for (Map<String, Object> exp : expected) {
            queries.add(List.of(resourceKind(exp), resourceNamespace(exp)));
        }
        queries.add(List.of("ServiceMonitor", monitoringNs));
        if (queries.stream().anyMatch(q -> "Service".equals(q.get(0)))) {
            queries.add(List.of("Service", "kube-system"));
        }

        Map<String, Map<String, Object>> merged = new LinkedHashMap<>();
        for (List<String> q : queries) {
            Map<String, String> query = new LinkedHashMap<>();
            query.put("kind", q.get(0));
            query.put("namespace", q.get(1));
            query.put("component_type", componentType);
            JsonNode resp = collectorClient.get(RESOURCES_PATH, query);
            JsonNode items = resp == null ? null : resp.get("items");
            if (items != null && items.isArray()) {
                for (JsonNode item : items) {
                    Map<String, Object> obj = FeatureJson.asMap(item);
                    if (obj.isEmpty()) {
                        continue;
                    }
                    merged.putIfAbsent(resourceKey(obj), obj);
                }
            }
        }
        return new ArrayList<>(merged.values());
    }

    private boolean belongsToComponent(Map<String, Object> actual, String componentType,
                                       List<Map<String, Object>> expected) {
        Map<String, Object> labels = FeatureJson.asMap(FeatureJson.asMap(actual.get("metadata")).get("labels"));
        String labelComp = FeatureJson.string(labels.get(TemplateResourceRenderer.LABEL_COMPONENT), "");
        if (!labelComp.isEmpty()) {
            return componentType.equals(labelComp);
        }
        return keysOf(expected).contains(resourceKey(actual));
    }

    private boolean isOwnedManaged(Map<String, Object> res) {
        Map<String, Object> labels = FeatureJson.asMap(FeatureJson.asMap(res.get("metadata")).get("labels"));
        return "kubepilot".equals(labels.get(TemplateResourceRenderer.LABEL_MANAGED_BY));
    }

    private boolean isDeletableManaged(Map<String, Object> res) {
        if (!isOwnedManaged(res)) {
            return false;
        }
        String kind = resourceKind(res);
        String name = resourceName(res);
        if ("ServiceMonitor".equals(kind)) {
            return name.startsWith("kubepilot-");
        }
        if ("Service".equals(kind)) {
            return name.startsWith("kubepilot-");
        }
        return false;
    }

    private String resolveClusterId(Object raw) {
        String value = raw == null ? "" : String.valueOf(raw).trim();
        if (value.isEmpty()) {
            value = properties.getClusterId();
        }
        return value == null || value.isBlank() ? "default" : value;
    }

    private List<Map<String, Object>> parseResources(String json) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : FeatureJson.list(json)) {
            if (o instanceof Map<?, ?>) {
                out.add(FeatureJson.asMap(o));
            }
        }
        return out;
    }

    private Set<String> keysOf(List<Map<String, Object>> resources) {
        Set<String> keys = new LinkedHashSet<>();
        for (Map<String, Object> r : resources) {
            keys.add(resourceKey(r));
        }
        return keys;
    }

    private String resourceKey(Map<String, Object> r) {
        return resourceKind(r) + "/" + resourceNamespace(r) + "/" + resourceName(r);
    }

    private String resourceKind(Map<String, Object> r) {
        return FeatureJson.string(r.get("kind"), "");
    }

    private String resourceNamespace(Map<String, Object> r) {
        return FeatureJson.string(FeatureJson.asMap(r.get("metadata")).get("namespace"), "");
    }

    private String resourceName(Map<String, Object> r) {
        return FeatureJson.string(FeatureJson.asMap(r.get("metadata")).get("name"), "");
    }

    private String digestLabel(Map<String, Object> r) {
        Map<String, Object> meta = FeatureJson.asMap(r.get("metadata"));
        String v = FeatureJson.string(FeatureJson.asMap(meta.get("labels")).get(TemplateResourceRenderer.LABEL_DIGEST), "");
        if (v.isEmpty()) {
            v = FeatureJson.string(FeatureJson.asMap(meta.get("annotations")).get(TemplateResourceRenderer.ANNOTATION_DIGEST), "");
        }
        return v;
    }

    private Map<String, Object> diffEntry(String action, String kind, String ns, String name, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("action", action);
        m.put("kind", kind);
        m.put("namespace", ns);
        m.put("name", name);
        m.put("reason", reason);
        return m;
    }

    private boolean portsEqual(Object expPorts, Object actPorts) {
        List<Object> exp = FeatureJson.asList(expPorts);
        List<Object> act = FeatureJson.asList(actPorts);
        if (exp.size() != act.size()) {
            return false;
        }
        for (int i = 0; i < exp.size(); i++) {
            Map<String, Object> e = FeatureJson.asMap(exp.get(i));
            Map<String, Object> a = FeatureJson.asMap(act.get(i));
            for (String field : List.of("name", "port", "targetPort")) {
                Object ev = e.get(field);
                Object av = a.get(field);
                if (ev instanceof Number en && av instanceof Number an) {
                    if (en.longValue() != an.longValue()) {
                        return false;
                    }
                } else if (!String.valueOf(ev).equals(String.valueOf(av))) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean deepEqualsNormalized(Object a, Object b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        if (a instanceof Map<?, ?> ma && b instanceof Map<?, ?> mb) {
            Map<String, Object> ea = FeatureJson.asMap(ma);
            Map<String, Object> eb = FeatureJson.asMap(mb);
            if (!ea.keySet().equals(eb.keySet())) {
                return false;
            }
            for (String k : ea.keySet()) {
                if (!deepEqualsNormalized(ea.get(k), eb.get(k))) {
                    return false;
                }
            }
            return true;
        }
        if (a instanceof List<?> la && b instanceof List<?> lb) {
            List<Object> ea = FeatureJson.asList(la);
            List<Object> eb = FeatureJson.asList(lb);
            if (ea.size() != eb.size()) {
                return false;
            }
            for (int i = 0; i < ea.size(); i++) {
                if (!deepEqualsNormalized(ea.get(i), eb.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (a instanceof Number na && b instanceof Number nb) {
            return Double.compare(na.doubleValue(), nb.doubleValue()) == 0;
        }
        return String.valueOf(a).equals(String.valueOf(b));
    }

    private Map<String, Object> mapRow(ResultSet rs, int rowNum) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getLong("id"));
        row.put("cluster_id", rs.getString("cluster_id"));
        row.put("component_type", rs.getString("component_type"));
        row.put("template_key", rs.getString("template_key"));
        row.put("template_version", rs.getInt("template_version"));
        row.put("template_id", rs.getLong("template_id"));
        long prev = rs.getLong("previous_template_id");
        row.put("previous_template_id", rs.wasNull() ? null : prev);
        row.put("status", rs.getString("status"));
        row.put("health_status", rs.getString("health_status"));
        row.put("expected_digest", rs.getString("expected_digest"));
        row.put("applied_digest", rs.getString("applied_digest"));
        row.put("resources_json", rs.getString("resources_json"));
        row.put("params_override_json", rs.getString("params_override_json"));
        row.put("desired", rs.getBoolean("desired"));
        long hb = rs.getLong("heartbeat_at_ms");
        row.put("heartbeat_at_ms", rs.wasNull() ? null : hb);
        long sync = rs.getLong("last_sync_at_ms");
        row.put("last_sync_at_ms", rs.wasNull() ? null : sync);
        row.put("last_error", rs.getString("last_error"));
        row.put("reconcile_count", rs.getInt("reconcile_count"));
        row.put("created_at_ms", rs.getLong("created_at_ms"));
        row.put("updated_at_ms", rs.getLong("updated_at_ms"));
        return row;
    }

    public Map<String, Object> toView(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.get("id"));
        out.put("cluster_id", row.get("cluster_id"));
        out.put("component_type", row.get("component_type"));
        out.put("template_key", row.get("template_key"));
        out.put("template_version", row.get("template_version"));
        out.put("template_id", row.get("template_id"));
        out.put("previous_template_id", row.get("previous_template_id"));
        out.put("status", row.get("status"));
        out.put("health_status", row.get("health_status"));
        out.put("expected_digest", row.get("expected_digest"));
        out.put("applied_digest", row.get("applied_digest"));
        out.put("resources", parseResources((String) row.get("resources_json")));
        out.put("params_override", FeatureJson.map((String) row.get("params_override_json")));
        out.put("desired", row.get("desired"));
        out.put("heartbeat_at", FeatureJson.iso((Long) row.get("heartbeat_at_ms")));
        out.put("last_sync_at", FeatureJson.iso((Long) row.get("last_sync_at_ms")));
        out.put("last_error", row.get("last_error"));
        out.put("reconcile_count", row.get("reconcile_count"));
        return out;
    }

    private Map<String, Object> mapSyncRun(ResultSet rs, int rowNum) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getLong("id"));
        long bid = rs.getLong("binding_id");
        row.put("binding_id", rs.wasNull() ? null : bid);
        row.put("component_type", rs.getString("component_type"));
        row.put("trigger_type", rs.getString("trigger_type"));
        row.put("status", rs.getString("status"));
        row.put("expected_digest", rs.getString("expected_digest"));
        row.put("applied_digest", rs.getString("applied_digest"));
        row.put("details_json", rs.getString("details_json"));
        row.put("error_message", rs.getString("error_message"));
        row.put("started_at_ms", rs.getLong("started_at_ms"));
        long fin = rs.getLong("finished_at_ms");
        row.put("finished_at_ms", rs.wasNull() ? null : fin);
        return row;
    }

    private Map<String, Object> toSyncRunView(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.get("id"));
        out.put("binding_id", row.get("binding_id"));
        out.put("component_type", row.get("component_type"));
        out.put("trigger_type", row.get("trigger_type"));
        out.put("status", row.get("status"));
        out.put("expected_digest", row.get("expected_digest"));
        out.put("applied_digest", row.get("applied_digest"));
        out.put("details", FeatureJson.map((String) row.get("details_json")));
        out.put("error_message", row.get("error_message"));
        out.put("started_at", FeatureJson.iso((Long) row.get("started_at_ms")));
        out.put("finished_at", FeatureJson.iso((Long) row.get("finished_at_ms")));
        return out;
    }
}
