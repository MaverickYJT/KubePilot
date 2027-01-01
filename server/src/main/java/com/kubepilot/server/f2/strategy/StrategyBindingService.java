package com.kubepilot.server.f2.strategy;

import com.fasterxml.jackson.databind.JsonNode;
import com.kubepilot.server.client.CollectorClient;
import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.observability.FeatureAudit;
import com.kubepilot.server.observability.FeatureJson;
import com.kubepilot.server.observability.ObservabilityProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class StrategyBindingService {
    private static final Logger log = LoggerFactory.getLogger(StrategyBindingService.class);
    private static final String RESOURCES_BASE = "/internal/v1/observability/resources";

    private final StrategyRepository repo;
    private final StrategyTemplateService templateService;
    private final StrategyMappingService mappingService;
    private final PodMonitorRenderer renderer;
    private final CollectorClient collectorClient;
    private final ObservabilityProperties properties;
    private final FeatureAudit audit;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public StrategyBindingService(StrategyRepository repo, StrategyTemplateService templateService,
                                  StrategyMappingService mappingService, PodMonitorRenderer renderer,
                                  CollectorClient collectorClient, ObservabilityProperties properties,
                                  FeatureAudit audit) {
        this.repo = repo;
        this.templateService = templateService;
        this.mappingService = mappingService;
        this.renderer = renderer;
        this.collectorClient = collectorClient;
        this.properties = properties;
        this.audit = audit;
    }

    public Map<String, Object> listBindings(Map<String, String> params) {
        int page = Math.max(1, FeatureJson.integer(params.get("page"), 1));
        int pageSize = Math.min(500, Math.max(1, FeatureJson.integer(params.get("page_size"), 20)));
        return repo.listBindings(params, page, pageSize);
    }

    public Map<String, Object> getBinding(long id) {
        Map<String, Object> row = repo.bindingRowById(id);
        if (row == null) {
            throw FeatureException.notFound("Pod 监控绑定不存在: " + id);
        }
        return repo.toBindingMap(row);
    }

    public Map<String, Object> syncBinding(long id) {
        Map<String, Object> row = repo.bindingRowById(id);
        if (row == null) {
            throw FeatureException.notFound("Pod 监控绑定不存在: " + id);
        }
        if ("UNBOUND".equals(row.get("status"))) {
            throw FeatureException.conflict("绑定已解绑，请执行 reconcile 自动重建");
        }
        Map<String, Object> obj = FeatureJson.map(FeatureJson.string(row.get("rendered_spec_json"), "{}"));
        long now = System.currentTimeMillis();
        try {
            applyResources(List.of(obj));
            repo.updateBindingSyncState(id, "SYNCED", FeatureJson.string(row.get("desired_digest"), ""), "", now);
            audit.success("SYNC", "POD_MONITOR_BINDING", FeatureJson.string(row.get("monitor_name"), ""), null,
                    Map.of("id", id), Map.of("status", "SYNCED"));
            return getBinding(id);
        } catch (Exception e) {
            String msg = shortErr(e);
            repo.updateBindingSyncState(id, "ERROR", FeatureJson.string(row.get("applied_digest"), ""), msg, now);
            audit.failed("SYNC", "POD_MONITOR_BINDING", FeatureJson.string(row.get("monitor_name"), ""), null,
                    Map.of("id", id), "sync_failed", msg);
            throw new FeatureException(502, "sync_failed", "PodMonitor 下发失败: " + msg);
        }
    }

    public Map<String, Object> unbindBinding(long id) {
        Map<String, Object> row = repo.bindingRowById(id);
        if (row == null) {
            throw FeatureException.notFound("Pod 监控绑定不存在: " + id);
        }
        String note = "手动解绑";
        try {
            deleteResources(List.of(monitorRef(row)));
        } catch (Exception e) {
            note = "手动解绑（远端删除异常: " + shortErr(e) + "）";
            log.warn("unbind delete monitor failed for {}: {}", row.get("monitor_name"), e.getMessage());
        }
        repo.markBindingUnbound(id, note, System.currentTimeMillis());
        audit.success("UNBIND", "POD_MONITOR_BINDING", FeatureJson.string(row.get("monitor_name"), ""), null,
                Map.of("id", id), Map.of("status", "UNBOUND"));
        return getBinding(id);
    }

    public Map<String, Object> reconcile(Map<String, Object> body) {
        Map<String, Object> safeBody = body == null ? Map.of() : body;
        if (!running.compareAndSet(false, true)) {
            Map<String, Object> busy = emptyStats();
            busy.put("skipped_reason", "reconcile_in_progress");
            return busy;
        }
        try {
            return doReconcile(safeBody);
        } finally {
            running.set(false);
        }
    }

    private Map<String, Object> doReconcile(Map<String, Object> body) {
        Map<String, Object> stats = emptyStats();
        List<Map<String, Object>> items = new ArrayList<>();
        stats.put("items", items);

        String nsFilter = str(body.get("namespace"));
        String podUidFilter = str(body.get("pod_uid"));
        boolean cleanupSafe = true;

        List<Map<String, Object>> livePods = new ArrayList<>();
        try {
            livePods = fetchLivePods(nsFilter);
        } catch (Exception e) {
            cleanupSafe = false;
            log.warn("reconcile fetch live pods failed, cleanup disabled: {}", e.getMessage());
        }

        Map<String, Map<String, Object>> liveMonByKey = new HashMap<>();
        try {
            for (Map<String, Object> m : fetchLivePodMonitors()) {
                Map<String, Object> meta = FeatureJson.asMap(m.get("metadata"));
                String ns = FeatureJson.string(meta.get("namespace"), renderer.monitorNamespace());
                String name = FeatureJson.string(meta.get("name"), "");
                if (!name.isEmpty()) {
                    liveMonByKey.put(ns + "/" + name, m);
                }
            }
        } catch (Exception e) {
            cleanupSafe = false;
            log.warn("reconcile fetch live PodMonitors failed, cleanup disabled: {}", e.getMessage());
        }

        Map<String, Map<String, Object>> liveByUid = new HashMap<>();
        for (Map<String, Object> p : livePods) {
            String uid = str(p.get("uid"));
            if (!uid.isEmpty()) {
                liveByUid.put(uid, p);
            }
        }

        Set<String> processedUids = new HashSet<>();
        Set<String> managedKeys = new HashSet<>();
        Set<String> matchedDbIds = new HashSet<>();
        long now = System.currentTimeMillis();

        for (Map<String, Object> row : repo.queryProfileRows(nsFilter)) {
            String podUid = FeatureJson.string(row.get("pod_uid"), "");
            if (podUid.isEmpty() || !processedUids.add(podUid)) {
                continue;
            }
            if (!podUidFilter.isEmpty() && !podUidFilter.equals(podUid)) {
                continue;
            }

            Map<String, Object> existing = repo.bindingRowByBindingKey(renderer.bindingKeyOf(podUid));
            if (existing == null) {
                existing = repo.activeBindingByPodUid(podUid);
            }
            Map<String, Object> profile = repo.toProfileSummary(row);
            boolean unknown = "UNKNOWN".equalsIgnoreCase(FeatureJson.string(profile.get("app_type"), "UNKNOWN"))
                    || "UNDISCOVERABLE".equals(FeatureJson.string(profile.get("discovery_status"), ""));

            if (existing != null && !"UNBOUND".equals(existing.get("status"))) {
                managedKeys.add(FeatureJson.string(existing.get("monitor_namespace"), renderer.monitorNamespace())
                        + "/" + existing.get("monitor_name"));
                matchedDbIds.add(String.valueOf(existing.get("id")));

                if (unknown) {
                    if (cleanupSafe) {
                        unbindRowQuietly(existing, "画像变为 UNKNOWN，自动解绑");
                        inc(stats, "deleted");
                        items.add(item(existing, "unbound_unknown"));
                    } else {
                        inc(stats, "skipped");
                    }
                    continue;
                }

                // Version pinning: never re-render existing bindings with new template versions.
                Map<String, Object> desiredObj = FeatureJson.map(FeatureJson.string(existing.get("rendered_spec_json"), "{}"));
                String desiredDigest = FeatureJson.string(existing.get("desired_digest"), "");
                long id = FeatureJson.longValue(existing.get("id"), 0L);
                String monKey = FeatureJson.string(existing.get("monitor_namespace"), renderer.monitorNamespace())
                        + "/" + existing.get("monitor_name");
                Map<String, Object> liveMon = liveMonByKey.get(monKey);

                if (liveMon == null || !monitorMatches(desiredObj, liveMon)) {
                    try {
                        applyResources(List.of(desiredObj));
                        repo.updateBindingSyncState(id, "SYNCED", desiredDigest, "", now);
                        inc(stats, "updated");
                        items.add(item(existing, "repaired"));
                    } catch (Exception e) {
                        repo.updateBindingSyncState(id, "ERROR", FeatureJson.string(existing.get("applied_digest"), ""),
                                shortErr(e), now);
                        inc(stats, "failed");
                        items.add(item(existing, "error"));
                    }
                } else {
                    if (!desiredDigest.equals(FeatureJson.string(existing.get("applied_digest"), ""))
                            || !"SYNCED".equals(existing.get("status"))
                            || !FeatureJson.string(existing.get("last_error"), "").isEmpty()) {
                        repo.updateBindingSyncState(id, "SYNCED", desiredDigest, "", now);
                    }
                    inc(stats, "unchanged");
                }
                continue;
            }

            if (unknown) {
                inc(stats, "skipped");
                continue;
            }
            Map<String, Object> mapping = mappingService.selectMappingForProfile(profile);
            if (mapping == null) {
                inc(stats, "skipped");
                continue;
            }
            Map<String, Object> tRow = repo.templateRowById(FeatureJson.longValue(mapping.get("strategy_template_id"), 0L));
            if (tRow == null || !"PUBLISHED".equals(tRow.get("status"))) {
                String key = tRow != null ? FeatureJson.string(tRow.get("template_key"), "") : "";
                tRow = key.isEmpty() ? null : repo.latestPublishedByKey(key);
            }
            if (tRow == null || !"PUBLISHED".equals(tRow.get("status"))) {
                inc(stats, "skipped");
                continue;
            }
            Map<String, Object> livePod = liveByUid.get(podUid);
            if (livePod == null) {
                inc(stats, "skipped");
                continue;
            }

            Map<String, Object> templateMap = templateService.getTemplate(FeatureJson.longValue(tRow.get("id"), 0L));
            Map<String, Object> mappingParams = FeatureJson.asMap(mapping.get("params"));
            Map<String, Object> rendered = renderer.render(profile, templateMap, mappingParams, livePod);
            Map<String, Object> obj = FeatureJson.asMap(rendered.get("object"));
            Map<String, Object> meta = FeatureJson.asMap(obj.get("metadata"));
            String monitorName = FeatureJson.string(meta.get("name"), "");
            String monitorNs = FeatureJson.string(meta.get("namespace"), renderer.monitorNamespace());
            managedKeys.add(monitorNs + "/" + monitorName);

            Map<String, Object> fields = bindingFields(
                    renderer.bindingKeyOf(podUid), podUid,
                    FeatureJson.string(profile.get("namespace"), FeatureJson.string(row.get("namespace"), "")),
                    FeatureJson.string(profile.get("pod_name"), FeatureJson.string(row.get("pod_name"), "")),
                    row, profile, tRow, mapping, obj,
                    FeatureJson.string(rendered.get("digest"), ""), existing, now);

            long id;
            try {
                if (existing != null) {
                    id = FeatureJson.longValue(existing.get("id"), 0L);
                    fields.put("applied_digest", FeatureJson.string(existing.get("applied_digest"), ""));
                    repo.updateBindingRow(id, fields);
                } else {
                    try {
                        id = repo.insertBinding(fields);
                    } catch (DuplicateKeyException dup) {
                        Map<String, Object> dupRow = repo.bindingRowByBindingKey(renderer.bindingKeyOf(podUid));
                        id = FeatureJson.longValue(dupRow.get("id"), 0L);
                        repo.updateBindingRow(id, fields);
                    }
                }
            } catch (Exception e) {
                inc(stats, "failed");
                log.warn("reconcile persist binding failed for pod {}: {}", podUid, e.getMessage());
                continue;
            }
            matchedDbIds.add(String.valueOf(id));

            try {
                applyResources(List.of(obj));
                repo.updateBindingSyncState(id, "SYNCED", FeatureJson.string(rendered.get("digest"), ""), "", now);
                inc(stats, existing != null ? "updated" : "created");
                Map<String, Object> it = new LinkedHashMap<>();
                it.put("id", id);
                it.put("monitor_name", monitorName);
                it.put("action", "created");
                items.add(it);
            } catch (Exception e) {
                repo.updateBindingSyncState(id, "ERROR", "", shortErr(e), now);
                inc(stats, "failed");
                Map<String, Object> it = new LinkedHashMap<>();
                it.put("id", id);
                it.put("monitor_name", monitorName);
                it.put("action", "error");
                it.put("error", shortErr(e));
                items.add(it);
            }
        }

        // Orphan cleanup only when both cluster reads succeeded.
        if (cleanupSafe && podUidFilter.isEmpty()) {
            Map<String, String> nsQuery = new LinkedHashMap<>();
            if (!nsFilter.isEmpty()) {
                nsQuery.put("namespace", nsFilter);
            }
            for (Map<String, Object> b : repo.queryBindingRows(nsQuery)) {
                if ("UNBOUND".equals(b.get("status"))) {
                    continue;
                }
                String key = FeatureJson.string(b.get("monitor_namespace"), renderer.monitorNamespace())
                        + "/" + b.get("monitor_name");
                managedKeys.add(key);
                String uid = FeatureJson.string(b.get("pod_uid"), "");
                if (!liveByUid.containsKey(uid)) {
                    try {
                        unbindRowQuietly(b, "Pod 已不存在，自动清理");
                        inc(stats, "deleted");
                        items.add(item(b, "unbound_orphan_pod"));
                    } catch (Exception e) {
                        inc(stats, "failed");
                        log.warn("cleanup orphan binding {} failed: {}", b.get("id"), e.getMessage());
                    }
                }
            }

            for (Map.Entry<String, Map<String, Object>> e : liveMonByKey.entrySet()) {
                Map<String, Object> m = e.getValue();
                Map<String, Object> meta = FeatureJson.asMap(m.get("metadata"));
                Map<String, Object> labels = FeatureJson.asMap(meta.get("labels"));
                if (!isPodBindingMonitor(labels)) {
                    continue;
                }
                if (!managedKeys.contains(e.getKey())) {
                    try {
                        String monNs = FeatureJson.string(meta.get("namespace"), renderer.monitorNamespace());
                        String monName = FeatureJson.string(meta.get("name"), "");
                        deleteResources(List.of(refMap(monNs, monName)));
                        inc(stats, "deleted");
                        Map<String, Object> it = new LinkedHashMap<>();
                        it.put("monitor_name", monName);
                        it.put("action", "deleted_orphan_monitor");
                        items.add(it);
                    } catch (Exception ex) {
                        log.warn("delete orphan monitor {} failed: {}", e.getKey(), ex.getMessage());
                    }
                }
            }
        }
        return stats;
    }

    public Map<String, Object> upgradeBindings(Map<String, Object> body) {
        Map<String, Object> safeBody = body == null ? Map.of() : body;
        Object tidObj = safeBody.get("strategy_template_id");
        if (tidObj == null || String.valueOf(tidObj).isBlank()) {
            throw new FeatureException(400, "validation_error", "strategy_template_id 必填");
        }
        long tid = FeatureJson.longValue(tidObj, 0L);
        Map<String, Object> tRow = repo.templateRowById(tid);
        if (tRow == null) {
            throw FeatureException.notFound("策略模板不存在: " + tid);
        }
        if (!"PUBLISHED".equals(tRow.get("status"))) {
            throw new FeatureException(400, "template_not_published", "仅已发布（PUBLISHED）模板可用于升级绑定");
        }
        Map<String, Object> templateMap = templateService.getTemplate(tid);

        Set<String> idFilter = null;
        if (safeBody.get("binding_ids") instanceof List<?> rawIds && !rawIds.isEmpty()) {
            idFilter = new HashSet<>();
            for (Object o : rawIds) {
                idFilter.add(String.valueOf(o));
            }
        }

        Map<String, String> filters = new LinkedHashMap<>();
        String ns = str(safeBody.get("namespace"));
        if (!ns.isEmpty()) {
            filters.put("namespace", ns);
        }
        String appType = str(safeBody.get("app_type"));
        if (!appType.isEmpty()) {
            filters.put("app_type", appType);
        }

        Map<String, Map<String, Object>> liveByUid = new HashMap<>();
        try {
            for (Map<String, Object> p : fetchLivePods(ns.isEmpty() ? null : ns)) {
                String uid = str(p.get("uid"));
                if (!uid.isEmpty()) {
                    liveByUid.put(uid, p);
                }
            }
        } catch (Exception e) {
            log.warn("upgrade fetch live pods failed (continuing with profile data): {}", e.getMessage());
        }

        int upgraded = 0;
        int failed = 0;
        List<Map<String, Object>> items = new ArrayList<>();
        long now = System.currentTimeMillis();
        Map<String, Object> bodyParams = safeBody.get("params") instanceof Map<?, ?>
                ? FeatureJson.asMap(safeBody.get("params")) : Map.of();

        for (Map<String, Object> b : repo.queryBindingRows(filters)) {
            if ("UNBOUND".equals(b.get("status"))) {
                continue;
            }
            long id = FeatureJson.longValue(b.get("id"), 0L);
            if (idFilter != null && !idFilter.contains(String.valueOf(id))) {
                continue;
            }
            try {
                Map<String, Object> profileRow = repo.profileRowById(FeatureJson.longValue(b.get("profile_id"), 0L));
                if (profileRow == null) {
                    profileRow = repo.profileRowByPodUid(FeatureJson.string(b.get("pod_uid"), ""));
                }
                if (profileRow == null) {
                    throw new IllegalStateException("服务画像不存在");
                }
                Map<String, Object> profile = repo.toProfileSummary(profileRow);
                Map<String, Object> mapping = mappingService.selectMappingForProfile(profile);
                Map<String, Object> params = mapping != null
                        ? new LinkedHashMap<>(FeatureJson.asMap(mapping.get("params"))) : new LinkedHashMap<>();
                params.putAll(bodyParams);

                String podUid = FeatureJson.string(b.get("pod_uid"), "");
                Map<String, Object> rendered = renderer.render(profile, templateMap, params, liveByUid.get(podUid));
                Map<String, Object> obj = FeatureJson.asMap(rendered.get("object"));
                // Keep original monitor name/namespace so in-place upgrade never creates orphans.
                Map<String, Object> meta = new LinkedHashMap<>(FeatureJson.asMap(obj.get("metadata")));
                meta.put("name", b.get("monitor_name"));
                meta.put("namespace", b.get("monitor_namespace"));
                obj.put("metadata", meta);

                Map<String, Object> fields = new LinkedHashMap<>();
                fields.put("pod_uid", b.get("pod_uid"));
                fields.put("namespace", b.get("namespace"));
                fields.put("pod_name", b.get("pod_name"));
                fields.put("profile_id", b.get("profile_id"));
                fields.put("strategy_template_id", tRow.get("id"));
                fields.put("strategy_template_key", tRow.get("template_key"));
                fields.put("strategy_version", tRow.get("version"));
                fields.put("mapping_id", mapping != null ? mapping.get("id") : b.get("mapping_id"));
                fields.put("monitor_name", b.get("monitor_name"));
                fields.put("monitor_namespace", b.get("monitor_namespace"));
                fields.put("rendered_spec_json", FeatureJson.json(obj));
                fields.put("desired_digest", rendered.get("digest"));
                fields.put("applied_digest", b.get("applied_digest"));
                fields.put("status", "PENDING");
                fields.put("cmdb_sync_status", b.get("cmdb_sync_status"));
                fields.put("cmdb_version", b.get("cmdb_version"));
                fields.put("last_error", "");
                fields.put("bound_at_ms", b.get("bound_at_ms"));
                fields.put("last_sync_at_ms", null);
                repo.updateBindingRow(id, fields);

                applyResources(List.of(obj));
                repo.updateBindingSyncState(id, "SYNCED", FeatureJson.string(rendered.get("digest"), ""), "", now);
                upgraded++;
                Map<String, Object> it = new LinkedHashMap<>();
                it.put("id", id);
                it.put("monitor_name", b.get("monitor_name"));
                it.put("strategy_version", tRow.get("version"));
                it.put("ok", true);
                items.add(it);
            } catch (Exception e) {
                failed++;
                repo.updateBindingSyncState(id, "ERROR", FeatureJson.string(b.get("applied_digest"), ""),
                        shortErr(e), now);
                Map<String, Object> it = new LinkedHashMap<>();
                it.put("id", id);
                it.put("monitor_name", b.get("monitor_name"));
                it.put("ok", false);
                it.put("error", shortErr(e));
                items.add(it);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("upgraded", upgraded);
        out.put("failed", failed);
        out.put("strategy_template_id", tid);
        out.put("strategy_version", tRow.get("version"));
        out.put("items", items);
        audit.success("UPGRADE", "POD_MONITOR_BINDING", String.valueOf(tid), ns, body, Map.of("upgraded", upgraded, "failed", failed));
        return out;
    }

    public Map<String, Object> orphanBindings() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> items = new ArrayList<>();
        Map<String, Boolean> liveByUid = new HashMap<>();
        try {
            for (Map<String, Object> p : fetchLivePods(null)) {
                liveByUid.put(str(p.get("uid")), Boolean.TRUE);
            }
        } catch (Exception e) {
            out.put("items", items);
            out.put("total", 0);
            out.put("warning", "无法读取实时 Pod 列表: " + shortErr(e));
            return out;
        }
        for (Map<String, Object> b : repo.queryBindingRows(Map.of())) {
            if ("UNBOUND".equals(b.get("status"))) {
                continue;
            }
            if (!liveByUid.containsKey(FeatureJson.string(b.get("pod_uid"), ""))) {
                items.add(repo.toBindingMap(b));
            }
        }
        out.put("items", items);
        out.put("total", items.size());
        return out;
    }

    @Scheduled(fixedDelayString = "${kubepilot.observability.strategy-reconcile-interval-ms:10000}",
            initialDelayString = "${kubepilot.observability.strategy-reconcile-initial-delay-ms:20000}")
    public void scheduledReconcile() {
        if (!properties.isReconcileEnabled() || !running.compareAndSet(false, true)) {
            return;
        }
        try {
            doReconcile(Map.of());
        } catch (Exception e) {
            log.warn("scheduled strategy reconcile failed: {}", e.getMessage());
        } finally {
            running.set(false);
        }
    }

    private Map<String, Object> bindingFields(String bindingKey, String podUid, String ns, String podName,
                                              Map<String, Object> profileRow, Map<String, Object> profile,
                                              Map<String, Object> tRow, Map<String, Object> mapping,
                                              Map<String, Object> obj, String desiredDigest,
                                              Map<String, Object> existing, long now) {
        Map<String, Object> meta = FeatureJson.asMap(obj.get("metadata"));
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("binding_key", bindingKey);
        fields.put("pod_uid", podUid);
        fields.put("namespace", ns);
        fields.put("pod_name", podName);
        fields.put("profile_id", profileRow.get("id"));
        fields.put("strategy_template_id", tRow.get("id"));
        fields.put("strategy_template_key", tRow.get("template_key"));
        fields.put("strategy_version", tRow.get("version"));
        fields.put("mapping_id", mapping.get("id"));
        fields.put("monitor_name", meta.get("name"));
        fields.put("monitor_namespace", meta.get("namespace"));
        fields.put("rendered_spec_json", FeatureJson.json(obj));
        fields.put("desired_digest", desiredDigest);
        fields.put("applied_digest", "");
        fields.put("status", "PENDING");
        fields.put("cmdb_sync_status", existing != null ? existing.get("cmdb_sync_status") : "PENDING");
        fields.put("cmdb_version", profile.get("cmdb_version") != null ? profile.get("cmdb_version") : 1L);
        fields.put("last_error", "");
        fields.put("bound_at_ms", existing != null && existing.get("bound_at_ms") != null ? existing.get("bound_at_ms") : now);
        fields.put("last_sync_at_ms", null);
        return fields;
    }

    private void unbindRowQuietly(Map<String, Object> row, String note) {
        long id = FeatureJson.longValue(row.get("id"), 0L);
        String extra = "";
        try {
            deleteResources(List.of(monitorRef(row)));
        } catch (Exception e) {
            extra = "（远端删除异常: " + shortErr(e) + "）";
        }
        repo.markBindingUnbound(id, note + extra, System.currentTimeMillis());
    }

    private Map<String, String> monitorRef(Map<String, Object> row) {
        return refMap(FeatureJson.string(row.get("monitor_namespace"), renderer.monitorNamespace()),
                FeatureJson.string(row.get("monitor_name"), ""));
    }

    private Map<String, String> refMap(String namespace, String name) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("kind", "PodMonitor");
        m.put("namespace", namespace);
        m.put("name", name);
        return m;
    }

    private boolean monitorMatches(Map<String, Object> desiredObj, Map<String, Object> liveObj) {
        Map<String, Object> liveMeta = FeatureJson.asMap(liveObj.get("metadata"));
        String managed = FeatureJson.string(FeatureJson.asMap(liveMeta.get("labels")).get("app.kubernetes.io/managed-by"), "");
        if (!"kubepilot".equals(managed)) {
            return false;
        }
        return FeatureJson.digest(desiredObj.get("spec")).equals(FeatureJson.digest(liveObj.get("spec")));
    }

    private boolean isPodBindingMonitor(Map<String, Object> labels) {
        if ("pod-binding".equals(labels.get("kubepilot.io/monitor-kind"))) {
            return true;
        }
        return labels.get("kubepilot.io/pod-uid") != null;
    }

    private List<Map<String, Object>> fetchLivePods(String namespace) {
        Map<String, String> q = new LinkedHashMap<>();
        if (namespace != null && !namespace.isBlank()) {
            q.put("namespace", namespace);
        }
        JsonNode resp = collectorClient.get("/internal/v1/observability/discovery/pods", q);
        return convertItems(resp == null ? null : resp.get("items"));
    }

    private List<Map<String, Object>> fetchLivePodMonitors() {
        Map<String, String> q = Map.of("kind", "PodMonitor", "namespace", renderer.monitorNamespace());
        JsonNode resp = collectorClient.get(RESOURCES_BASE, q);
        return convertItems(resp == null ? null : resp.get("items"));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> convertItems(JsonNode node) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (node == null || node.isNull()) {
            return out;
        }
        for (Object o : FeatureJson.asList(node)) {
            if (o instanceof Map<?, ?>) {
                out.add(new LinkedHashMap<>(FeatureJson.asMap(o)));
            } else {
                out.add(FeatureJson.MAPPER.convertValue(o, Map.class));
            }
        }
        return out;
    }

    private void applyResources(List<Map<String, Object>> resources) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("resources", resources);
        body.put("dry_run", false);
        JsonNode resp = collectorClient.post(RESOURCES_BASE + "/apply", body);
        if (resp != null && resp.has("results") && resp.get("results").isArray()) {
            for (JsonNode r : resp.get("results")) {
                if (r.has("applied") && !r.get("applied").asBoolean(true) && r.has("error")) {
                    throw new IllegalStateException("apply failed: " + r.get("error").asText());
                }
            }
        }
    }

    private void deleteResources(List<Map<String, String>> items) {
        for (int i = 0; i < items.size(); i += 100) {
            List<Map<String, String>> batch = items.subList(i, Math.min(items.size(), i + 100));
            collectorClient.post(RESOURCES_BASE + "/delete", Map.of("items", batch));
        }
    }

    private static Map<String, Object> emptyStats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("created", 0);
        m.put("updated", 0);
        m.put("unchanged", 0);
        m.put("deleted", 0);
        m.put("failed", 0);
        m.put("skipped", 0);
        return m;
    }

    private static void inc(Map<String, Object> stats, String key) {
        stats.put(key, FeatureJson.integer(stats.get(key), 0) + 1);
    }

    private static Map<String, Object> item(Map<String, Object> row, String action) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", row.get("id"));
        m.put("monitor_name", row.get("monitor_name"));
        m.put("action", action);
        return m;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static String shortErr(Throwable e) {
        String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        return msg.length() > 500 ? msg.substring(0, 500) : msg;
    }
}
