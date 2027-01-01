package com.kubepilot.server.f2.discovery;

import com.kubepilot.server.observability.FeatureJson;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
public class DiscoveryProfileStore {
    private final JdbcTemplate jdbc;
    private final org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate namedJdbc;
    private final DiscoveryRepository repo;

    public DiscoveryProfileStore(JdbcTemplate jdbc, DiscoveryRepository repo) {
        this.jdbc = jdbc;
        this.namedJdbc = new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(jdbc);
        this.repo = repo;
    }

    public String workloadKey(Map<String, Object> profile) {
        String ns = FeatureJson.string(profile.get("namespace"), "");
        String kind = FeatureJson.string(profile.get("workload_kind"), "");
        String name = FeatureJson.string(profile.get("workload_name"), "");
        if (name.isBlank()) {
            kind = kind.isBlank() ? "Pod" : kind;
            name = FeatureJson.string(profile.get("pod_name"), "");
        }
        return ns + ":" + kind + "/" + name;
    }

    public List<Integer> extractPorts(Map<String, Object> profile) {
        Set<Integer> ports = new LinkedHashSet<>();
        for (Object o : FeatureJson.asList(profile.get("ports"))) {
            if (o instanceof Map<?, ?> m) {
                int p = FeatureJson.integer(m.get("container_port"), FeatureJson.integer(m.get("port"), 0));
                if (p > 0 && p <= 65535) {
                    ports.add(p);
                }
            } else {
                int p = FeatureJson.integer(o, 0);
                if (p > 0 && p <= 65535) {
                    ports.add(p);
                }
            }
        }
        int mp = FeatureJson.integer(profile.get("management_port"), 0);
        if (mp > 0 && mp <= 65535) {
            ports.add(mp);
        }
        return new ArrayList<>(ports);
    }

    public long upsertProfile(Map<String, Object> profile, Map<String, Object> pod) {
        if (pod != null && !pod.isEmpty()) {
            String uid = FeatureJson.string(pod.get("uid"), FeatureJson.string(pod.get("pod_uid"), ""));
            if (!uid.isBlank()) {
                profile.put("pod_uid", uid);
            }
            profile.put("namespace", FeatureJson.string(pod.get("namespace"), FeatureJson.string(profile.get("namespace"), "")));
            profile.put("pod_name", FeatureJson.string(pod.get("name"), FeatureJson.string(pod.get("pod_name"), FeatureJson.string(profile.get("pod_name"), ""))));
            for (String key : List.of("node_name", "workload_kind", "workload_name", "labels", "annotations", "metadata_fingerprint", "image", "image_id")) {
                if (!hasText(profile.get(key)) && pod.get(key) != null) {
                    profile.put(key, pod.get(key));
                }
            }
        }
        return upsertProfile(profile);
    }

    private static boolean hasText(Object v) {
        return v != null && !String.valueOf(v).isBlank();
    }

    public long upsertProfile(Map<String, Object> profile) {
        long now = System.currentTimeMillis();
        String podUid = FeatureJson.string(profile.get("pod_uid"), "");
        if (podUid.isBlank()) {
            podUid = FeatureJson.string(profile.get("uid"), "");
        }
        String ns = FeatureJson.string(profile.get("namespace"), "");
        String podName = FeatureJson.string(profile.get("pod_name"), FeatureJson.string(profile.get("name"), ""));
        List<Integer> ports = extractPorts(profile);

        Map<String, Object> cmdbInfo = syncCmdbFromProfile(ns, FeatureJson.string(profile.get("workload_kind"), ""),
                FeatureJson.string(profile.get("workload_name"), ""), podName,
                FeatureJson.string(profile.get("app_type"), "UNKNOWN"),
                FeatureJson.string(profile.get("framework"), ""), FeatureJson.string(profile.get("version"), ""), profile);

        String appType = DiscoveryRuleService.normalizeAppType(cmdbInfo.getOrDefault("app_type", profile.get("app_type")));
        String framework = FeatureJson.string(cmdbInfo.get("framework"), FeatureJson.string(profile.get("framework"), ""));
        long cmdbVersion = FeatureJson.longValue(cmdbInfo.get("cmdb_version"), 1L);
        String cmdbSyncStatus = FeatureJson.string(cmdbInfo.get("sync_status"), "SYNCED");

        Map<String, Object> existing = repo.profileRowByPodUid(podUid);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("namespace", ns);
        params.put("pod_name", podName);
        params.put("node_name", FeatureJson.string(profile.get("node_name"), ""));
        params.put("workload_kind", FeatureJson.string(profile.get("workload_kind"), ""));
        params.put("workload_name", FeatureJson.string(profile.get("workload_name"), ""));
        params.put("service_name", FeatureJson.string(profile.get("service_name"), ""));
        params.put("app_type", appType);
        params.put("component_type", FeatureJson.string(profile.get("component_type"), "unknown"));
        params.put("framework", framework);
        params.put("version", truncate(FeatureJson.string(profile.get("version"), ""), 64));
        params.put("jvm_version", truncate(FeatureJson.string(profile.get("jvm_version"), ""), 64));
        params.put("pid", truncate(FeatureJson.string(profile.get("pid"), ""), 32));
        params.put("ports_json", FeatureJson.json(ports));
        Integer managementPort = profile.get("management_port") == null ? null : FeatureJson.integer(profile.get("management_port"), 0);
        if (managementPort != null && (managementPort <= 0 || managementPort > 65535)) {
            managementPort = null;
        }
        params.put("management_port", managementPort);
        params.put("metrics_path", FeatureJson.string(profile.get("metrics_path"), "/metrics"));
        params.put("protocol", FeatureJson.string(profile.get("protocol"), "http"));
        params.put("jvm_args", truncate(DiscoveryRedactor.redact(FeatureJson.string(profile.get("jvm_args"), "")), 2000));
        params.put("labels_json", FeatureJson.json(FeatureJson.asMap(profile.get("labels"))));
        params.put("annotations_json", FeatureJson.json(FeatureJson.asMap(profile.get("annotations"))));
        params.put("evidence_json", FeatureJson.json(FeatureJson.asMap(profile.get("evidence"))));
        params.put("confidence", FeatureJson.string(profile.get("confidence"), "LOW"));
        params.put("discovery_status", FeatureJson.string(profile.get("discovery_status"), "DISCOVERED"));
        params.put("metadata_fingerprint", FeatureJson.string(profile.get("metadata_fingerprint"), ""));
        params.put("image", FeatureJson.string(profile.get("image"), ""));
        params.put("image_id", truncate(FeatureJson.string(profile.get("image_id"), ""), 512));
        params.put("cmdb_version", cmdbVersion);
        params.put("cmdb_sync_status", cmdbSyncStatus);
        params.put("cmdb_sync_error", "");
        params.put("last_discovered_at_ms", now);
        params.put("last_seen_at_ms", now);
        params.put("updated_at_ms", now);
        params.put("pod_uid", podUid);

        if (existing != null) {
            namedJdbc.update("""
                    UPDATE service_profiles SET namespace=:namespace, pod_name=:pod_name, node_name=:node_name,
                      workload_kind=:workload_kind, workload_name=:workload_name, service_name=:service_name,
                      app_type=:app_type, component_type=:component_type, framework=:framework, version=:version,
                      jvm_version=:jvm_version, pid=:pid, ports_json=:ports_json, management_port=:management_port,
                      metrics_path=:metrics_path, protocol=:protocol, jvm_args=:jvm_args, labels_json=:labels_json,
                      annotations_json=:annotations_json, evidence_json=:evidence_json, confidence=:confidence,
                      discovery_status=:discovery_status, metadata_fingerprint=:metadata_fingerprint, image=:image,
                      image_id=:image_id, cmdb_version=:cmdb_version, cmdb_sync_status=:cmdb_sync_status,
                      cmdb_sync_error=:cmdb_sync_error, last_discovered_at_ms=:last_discovered_at_ms,
                      last_seen_at_ms=:last_seen_at_ms, updated_at_ms=:updated_at_ms,
                      profile_version=profile_version+1 WHERE pod_uid=:pod_uid
                    """, new org.springframework.jdbc.core.namedparam.MapSqlParameterSource(params));
            return ((Number) existing.get("id")).longValue();
        }

        params.put("created_at_ms", now);
        params.put("profile_version", 1);
        try {
            namedJdbc.update("""
                    INSERT INTO service_profiles (pod_uid, namespace, pod_name, node_name, workload_kind, workload_name,
                      service_name, app_type, component_type, framework, version, jvm_version, pid, ports_json,
                      management_port, metrics_path, protocol, jvm_args, labels_json, annotations_json, evidence_json,
                      confidence, discovery_status, metadata_fingerprint, image, image_id, profile_version, cmdb_version,
                      cmdb_sync_status, cmdb_sync_error, last_discovered_at_ms, last_seen_at_ms, created_at_ms, updated_at_ms)
                    VALUES (:pod_uid, :namespace, :pod_name, :node_name, :workload_kind, :workload_name, :service_name,
                      :app_type, :component_type, :framework, :version, :jvm_version, :pid, :ports_json, :management_port,
                      :metrics_path, :protocol, :jvm_args, :labels_json, :annotations_json, :evidence_json, :confidence,
                      :discovery_status, :metadata_fingerprint, :image, :image_id, :profile_version, :cmdb_version,
                      :cmdb_sync_status, :cmdb_sync_error, :last_discovered_at_ms, :last_seen_at_ms, :created_at_ms, :updated_at_ms)
                    """, new org.springframework.jdbc.core.namedparam.MapSqlParameterSource(params));
            Map<String, Object> inserted = repo.profileRowByPodUid(podUid);
            return inserted == null ? 0L : ((Number) inserted.get("id")).longValue();
        } catch (DuplicateKeyException ex) {
            namedJdbc.update("""
                    UPDATE service_profiles SET app_type=:app_type, framework=:framework, version=:version,
                      jvm_version=:jvm_version, ports_json=:ports_json, management_port=:management_port,
                      metrics_path=:metrics_path, discovery_status=:discovery_status, evidence_json=:evidence_json,
                      confidence=:confidence, metadata_fingerprint=:metadata_fingerprint, last_discovered_at_ms=:last_discovered_at_ms,
                      last_seen_at_ms=:last_seen_at_ms, updated_at_ms=:updated_at_ms, profile_version=profile_version+1
                    WHERE pod_uid=:pod_uid
                    """, new org.springframework.jdbc.core.namedparam.MapSqlParameterSource(params));
            Map<String, Object> row = repo.profileRowByPodUid(podUid);
            return row == null ? 0L : ((Number) row.get("id")).longValue();
        }
    }

    public Map<String, Object> syncCmdbFromProfile(String ns, String workloadKind, String workloadName, String podName,
                                                  String appType, String framework, String version, Map<String, Object> profile) {
        String kind = workloadKind.isBlank() ? (workloadName.isBlank() ? "Pod" : "Deployment") : workloadKind;
        String name = workloadName.isBlank() ? podName : workloadName;
        String workloadKey = ns + ":" + kind + "/" + name;
        long now = System.currentTimeMillis();
        Map<String, Object> existing = repo.cmdbRowByWorkloadKey(workloadKey);
        if (existing != null) {
            String src = FeatureJson.string(existing.get("source"), "PROFILE");
            boolean manual = "MANUAL".equalsIgnoreCase(src);
            String mergedAppType = manual ? FeatureJson.string(existing.get("app_type"), appType)
                    : (appType != null && !appType.isBlank() && !"UNKNOWN".equalsIgnoreCase(appType) ? appType
                        : FeatureJson.string(existing.get("app_type"), "UNKNOWN"));
            String mergedFramework = manual ? FeatureJson.string(existing.get("framework"), framework)
                    : (framework != null && !framework.isBlank() ? framework : FeatureJson.string(existing.get("framework"), ""));
            List<Object> versions = new ArrayList<>(FeatureJson.asList(FeatureJson.list(FeatureJson.string(existing.get("versions_json"), "[]"))));
            if (version != null && !version.isBlank() && !versions.contains(version)) {
                versions.add(version);
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("last_profile_app_type", appType);
            payload.put("last_profile_framework", framework);
            payload.put("sample_pod", podName);
            int updated = jdbc.update("""
                    UPDATE service_cmdb_records SET app_type=?, framework=?, versions_json=?, payload_json=?,
                      version=version+1, updated_at_ms=? WHERE id=?
                    """, mergedAppType, mergedFramework, FeatureJson.json(versions), FeatureJson.json(payload), now, existing.get("id"));
            if (updated == 0) {
                return Map.of("app_type", appType, "framework", framework, "cmdb_version", 1L, "sync_status", "SYNCED");
            }
            Map<String, Object> fresh = repo.cmdbRowById(((Number) existing.get("id")).longValue());
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("app_type", manual ? mergedAppType : (appType.isBlank() ? mergedAppType : appType));
            res.put("framework", manual ? mergedFramework : (framework.isBlank() ? mergedFramework : framework));
            res.put("cmdb_version", fresh == null ? 1L : FeatureJson.longValue(fresh.get("version"), 1L));
            res.put("sync_status", fresh == null ? "SYNCED" : FeatureJson.string(fresh.get("sync_status"), "SYNCED"));
            return res;
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sample_pod", podName);
        payload.put("source", "PROFILE");
        try {
            jdbc.update("""
                    INSERT INTO service_cmdb_records (workload_key, namespace, workload_kind, workload_name, app_type,
                      framework, module_type, versions_json, source, version, sync_status, payload_json, last_error,
                      created_at_ms, updated_at_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, workloadKey, ns, kind, name, appType == null || appType.isBlank() ? "UNKNOWN" : appType,
                    framework == null ? "" : framework, componentModule(appType),
                    FeatureJson.json(version == null || version.isBlank() ? List.of() : List.of(version)),
                    "PROFILE", 1L, "SYNCED", FeatureJson.json(payload), "", now, now);
        } catch (DuplicateKeyException ignored) {
            return syncCmdbFromProfile(ns, workloadKind, workloadName, podName, appType, framework, version, profile);
        }
        return Map.of("app_type", appType == null || appType.isBlank() ? "UNKNOWN" : appType, "framework", framework == null ? "" : framework,
                "cmdb_version", 1L, "sync_status", "SYNCED");
    }

    private static String componentModule(String appType) {
        String a = appType == null ? "" : appType.toUpperCase(Locale.ROOT);
        return switch (a) {
            case "THS" -> "app-server";
            case "TONGWEB" -> "app-server";
            case "TOMCAT" -> "web-server";
            case "SPRING", "JAVA" -> "microservice";
            default -> "";
        };
    }

    private static String truncate(String s, int max) {
        return s == null ? "" : (s.length() <= max ? s : s.substring(0, max));
    }
}
