package com.kubepilot.server.f2.discovery;

import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.observability.FeatureAudit;
import com.kubepilot.server.observability.FeatureJson;
import com.kubepilot.server.observability.ObservabilityProperties;
import com.kubepilot.server.observability.WebhookSender;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class DiscoveryCmdbService {
    private final JdbcTemplate jdbc;
    private final DiscoveryRepository repo;
    private final DiscoveryProfileStore profileStore;
    private final ObservabilityProperties properties;
    private final WebhookSender webhookSender;
    private final FeatureAudit audit;

    public DiscoveryCmdbService(JdbcTemplate jdbc, DiscoveryRepository repo, DiscoveryProfileStore profileStore,
                                ObservabilityProperties properties, WebhookSender webhookSender, FeatureAudit audit) {
        this.jdbc = jdbc;
        this.repo = repo;
        this.profileStore = profileStore;
        this.properties = properties;
        this.webhookSender = webhookSender;
        this.audit = audit;
    }

    public Map<String, Object> listCmdb(Map<String, String> params) {
        int page = clamp(FeatureJson.integer(params.get("page"), 1), 1, 100000);
        int pageSize = clamp(FeatureJson.integer(params.get("page_size"), 20), 1, 200);
        return repo.listCmdb(params.get("namespace"), params.get("app_type"), params.get("keyword"), page, pageSize);
    }

    public Map<String, Object> getCmdb(long id) {
        Map<String, Object> row = repo.cmdbRowById(id);
        if (row == null) {
            throw FeatureException.notFound("CMDB 记录不存在: " + id);
        }
        return repo.toCmdbMap(row);
    }

    public Map<String, Object> updateCmdb(long id, Map<String, Object> body) {
        Map<String, Object> row = repo.cmdbRowById(id);
        if (row == null) {
            throw FeatureException.notFound("CMDB 记录不存在: " + id);
        }
        boolean hasAny = body.containsKey("app_type") || body.containsKey("framework") || body.containsKey("module_type");
        if (!hasAny) {
            throw FeatureException.badRequest("至少需要提供 app_type、framework、module_type 之一");
        }
        String appType = body.get("app_type") != null
                ? DiscoveryRuleService.normalizeAppType(body.get("app_type")) : FeatureJson.string(row.get("app_type"), "UNKNOWN");
        String framework = body.get("framework") != null
                ? truncate(String.valueOf(body.get("framework")).trim(), 64) : FeatureJson.string(row.get("framework"), "");
        String moduleType = body.get("module_type") != null
                ? truncate(String.valueOf(body.get("module_type")).trim(), 64) : FeatureJson.string(row.get("module_type"), "");

        long newVersion = FeatureJson.longValue(row.get("version"), 1L) + 1;
        long now = System.currentTimeMillis();
        String workloadKey = FeatureJson.string(row.get("workload_key"), "");
        String ns = FeatureJson.string(row.get("namespace"), "");

        Map<String, Object> pushPayload = new LinkedHashMap<>();
        pushPayload.put("id", id);
        pushPayload.put("workload_key", workloadKey);
        pushPayload.put("namespace", ns);
        pushPayload.put("workload_kind", row.get("workload_kind"));
        pushPayload.put("workload_name", row.get("workload_name"));
        pushPayload.put("app_type", appType);
        pushPayload.put("framework", framework);
        pushPayload.put("module_type", moduleType);
        pushPayload.put("version", newVersion);
        pushPayload.put("source", "MANUAL");
        pushPayload.put("updated_at", FeatureJson.iso(now));

        String syncStatus = "SYNCED";
        String lastError = "";
        long lastSyncAt = now;
        String externalUrl = properties.getExternalCmdbUrl();
        if (externalUrl != null && !externalUrl.isBlank()) {
            try {
                WebhookSender.DeliveryResult res = webhookSender.post(externalUrl,
                        Map.of("Content-Type", "application/json"), pushPayload, Duration.ofSeconds(5));
                if (!res.ok()) {
                    syncStatus = "FAILED";
                    lastError = truncate("external CMDB HTTP " + res.statusCode() + " " + FeatureJson.string(res.error(), ""), 500);
                }
            } catch (Exception ex) {
                syncStatus = "FAILED";
                lastError = truncate("external CMDB push error: " + ex.getMessage(), 500);
            }
        }

        jdbc.update("""
                UPDATE service_cmdb_records SET app_type=?, framework=?, module_type=?, source='MANUAL', version=?,
                  sync_status=?, last_sync_at_ms=?, payload_json=?, last_error=?, updated_at_ms=? WHERE id=?
                """, appType, framework, moduleType, newVersion, syncStatus, lastSyncAt, FeatureJson.json(pushPayload),
                lastError, now, id);

        for (Map<String, Object> pr : repo.profileRowsByWorkload(ns, FeatureJson.string(row.get("workload_kind"), ""),
                FeatureJson.string(row.get("workload_name"), ""))) {
            String targetFramework = framework.isBlank() ? FeatureJson.string(pr.get("framework"), "") : framework;
            jdbc.update("""
                    UPDATE service_profiles SET app_type=?, framework=?, cmdb_version=?, cmdb_sync_status=?,
                      cmdb_sync_error=?, updated_at_ms=? WHERE id=?
                    """, appType, targetFramework, newVersion, syncStatus, lastError, now, pr.get("id"));
        }

        audit.success("UPDATE", "CMDB_RECORD", workloadKey, ns, body,
                Map.of("version", newVersion, "sync_status", syncStatus));
        return getCmdb(id);
    }

    public Map<String, Object> syncCmdb() {
        List<Map<String, Object>> pending = repo.cmdbRowsBySyncStatuses(List.of("FAILED", "PENDING"));
        int succeeded = 0;
        int failed = 0;
        for (Map<String, Object> row : pending) {
            boolean ok = pushExisting(row);
            if (ok) {
                succeeded++;
            } else {
                failed++;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("processed", pending.size());
        out.put("succeeded", succeeded);
        out.put("failed", failed);
        return out;
    }

    private boolean pushExisting(Map<String, Object> row) {
        long id = FeatureJson.longValue(row.get("id"), 0L);
        long now = System.currentTimeMillis();
        String externalUrl = properties.getExternalCmdbUrl();
        if (externalUrl == null || externalUrl.isBlank()) {
            jdbc.update("UPDATE service_cmdb_records SET sync_status='SYNCED', last_sync_at_ms=?, last_error='', updated_at_ms=? WHERE id=?",
                    now, now, id);
            return true;
        }
        try {
            WebhookSender.DeliveryResult res = webhookSender.post(externalUrl,
                    Map.of("Content-Type", "application/json"), repo.toCmdbMap(row), Duration.ofSeconds(5));
            if (res.ok()) {
                jdbc.update("UPDATE service_cmdb_records SET sync_status='SYNCED', last_sync_at_ms=?, last_error='', updated_at_ms=? WHERE id=?",
                        now, now, id);
                return true;
            }
            jdbc.update("UPDATE service_cmdb_records SET sync_status='FAILED', last_error=?, updated_at_ms=? WHERE id=?",
                    truncate("HTTP " + res.statusCode() + " " + FeatureJson.string(res.error(), ""), 500), now, id);
            return false;
        } catch (Exception ex) {
            jdbc.update("UPDATE service_cmdb_records SET sync_status='FAILED', last_error=?, updated_at_ms=? WHERE id=?",
                    truncate(String.valueOf(ex.getMessage()), 500), now, id);
            return false;
        }
    }

    public Map<String, Object> syncProfilesToCmdb() {
        int synced = 0;
        for (Map<String, Object> p : repo.allProfileRows()) {
            profileStore.syncCmdbFromProfile(
                    FeatureJson.string(p.get("namespace"), ""),
                    FeatureJson.string(p.get("workload_kind"), ""),
                    FeatureJson.string(p.get("workload_name"), ""),
                    FeatureJson.string(p.get("pod_name"), ""),
                    FeatureJson.string(p.get("app_type"), "UNKNOWN"),
                    FeatureJson.string(p.get("framework"), ""),
                    FeatureJson.string(p.get("version"), ""),
                    p);
            synced++;
        }
        Map<String, Object> pushResult = syncCmdb();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("synced_profiles", synced);
        out.put("external", pushResult);
        return out;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static String truncate(String s, int max) {
        return s == null ? "" : (s.length() <= max ? s : s.substring(0, max));
    }
}
