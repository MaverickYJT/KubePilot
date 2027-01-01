package com.kubepilot.server.f2.discovery;

import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.observability.FeatureAudit;
import com.kubepilot.server.observability.FeatureJson;
import com.kubepilot.server.observability.ObservabilityProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class DiscoveryTaskService {
    private static final Logger log = LoggerFactory.getLogger(DiscoveryTaskService.class);
    private static final int MAX_ITEMS_PER_TASK = 2000;

    private final DiscoveryRepository repo;
    private final DiscoveryEngine engine;
    private final DiscoveryRuleService ruleService;
    private final DiscoveryProfileStore profileStore;
    private final JdbcTemplate jdbc;
    private final FeatureAudit audit;
    private final ObservabilityProperties properties;
    private final ExecutorService executor;

    private final Set<Long> runningTasks = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean scheduledRunning = new AtomicBoolean(false);

    public DiscoveryTaskService(DiscoveryRepository repo, DiscoveryEngine engine, DiscoveryRuleService ruleService,
                                DiscoveryProfileStore profileStore, JdbcTemplate jdbc, FeatureAudit audit,
                                ObservabilityProperties properties,
                                @Qualifier("observabilityExecutor") ExecutorService executor) {
        this.repo = repo;
        this.engine = engine;
        this.ruleService = ruleService;
        this.profileStore = profileStore;
        this.jdbc = jdbc;
        this.audit = audit;
        this.properties = properties;
        this.executor = executor;
    }

    public Map<String, Object> listTasks(Map<String, String> params) {
        int page = clamp(FeatureJson.integer(params.get("page"), 1), 1, 100000);
        int pageSize = clamp(FeatureJson.integer(params.get("page_size"), 20), 1, 200);
        return repo.listTasks(params.get("status"), page, pageSize);
    }

    public Map<String, Object> getTask(long id) {
        Map<String, Object> row = repo.taskRowById(id);
        if (row == null) {
            throw FeatureException.notFound("发现任务不存在: " + id);
        }
        Map<String, Object> out = repo.toTaskMap(row);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> ir : repo.itemRowsByTask(id)) {
            items.add(repo.toItemMap(ir));
        }
        out.put("items", items);
        return out;
    }

    public Map<String, Object> createTask(String taskType, Map<String, Object> body, String idemHeader) {
        Map<String, Object> scope = new LinkedHashMap<>(FeatureJson.asMap(body.get("scope")));
        for (String k : List.of("namespace", "label_selector", "pod_uid", "workload_name", "rule_key")) {
            Object v = body.get(k);
            if (v != null && !String.valueOf(v).isBlank()) {
                scope.put(k, v);
            }
        }
        if (FeatureJson.asList(body.get("namespaces")).size() > 0) {
            scope.put("namespaces", FeatureJson.asList(body.get("namespaces")));
        }
        if (body.get("rule_id") != null) {
            scope.put("rule_id", FeatureJson.longValue(body.get("rule_id"), 0L));
        }
        scope.put("force", FeatureJson.bool(body.get("force"), false));

        String dedupeKey;
        if (idemHeader != null && !idemHeader.isBlank()) {
            dedupeKey = truncate("idem:" + idemHeader.trim(), 120);
            List<Map<String, Object>> existing = jdbc.queryForList(
                    "SELECT * FROM service_discovery_tasks WHERE dedupe_key = ? ORDER BY id DESC LIMIT 1", dedupeKey);
            if (!existing.isEmpty()) {
                Map<String, Object> out = repo.toTaskMap(existing.get(0));
                out.put("deduplicated", true);
                return out;
            }
        } else {
            dedupeKey = "scope:" + FeatureJson.digest(scope).substring(0, 40);
            Map<String, Object> active = repo.findActiveTaskByDedupe(dedupeKey);
            if (active != null) {
                Map<String, Object> out = repo.toTaskMap(active);
                out.put("deduplicated", true);
                return out;
            }
        }

        String type = taskType == null || taskType.isBlank() ? "MANUAL" : taskType.toUpperCase(Locale.ROOT);
        long now = System.currentTimeMillis();
        long taskId = repo.insertTask(type, scope, "PENDING", 0, "local-dev", dedupeKey, now);
        int count = populateItems(taskId, scope);
        jdbc.update("UPDATE service_discovery_tasks SET total_count = ? WHERE id = ?", count, taskId);
        audit.success("CREATE", "DISCOVERY_TASK", String.valueOf(taskId), null, scope, Map.of("total_count", count));
        submitExecute(taskId);
        return getTask(taskId);
    }

    public Map<String, Object> retryTask(long id) {
        Map<String, Object> row = repo.taskRowById(id);
        if (row == null) {
            throw FeatureException.notFound("发现任务不存在: " + id);
        }
        String status = FeatureJson.string(row.get("status"), "");
        if ("RUNNING".equals(status) || "PENDING".equals(status)) {
            throw FeatureException.conflict("任务正在执行中，无需重试");
        }
        long now = System.currentTimeMillis();
        int reset = repo.resetRetryableItems(id);
        jdbc.update("UPDATE service_discovery_items SET status='PENDING', next_retry_at_ms=NULL WHERE task_id=? AND status='RUNNING'", id);
        if (reset == 0) {
            // Nothing marked FAILED/UNDISCOVERABLE: rebuild items from scope to re-run failed/missing pods.
            jdbc.update("DELETE FROM service_discovery_items WHERE task_id = ?", id);
            populateItems(id, FeatureJson.map(FeatureJson.string(row.get("scope_json"), "{}")));
        }
        repo.incrementTaskRetry(id, now);
        audit.success("RETRY", "DISCOVERY_TASK", String.valueOf(id), null, Map.of("id", id), Map.of("retry", true));
        submitExecute(id);
        return getTask(id);
    }

    public Map<String, Object> rediscoverProfile(long profileId) {
        Map<String, Object> profile = repo.profileRowById(profileId);
        if (profile == null) {
            throw FeatureException.notFound("服务画像不存在: " + profileId);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("namespace", profile.get("namespace"));
        body.put("pod_uid", profile.get("pod_uid"));
        body.put("force", true);
        return createTask("REDISCOVER", body, null);
    }

    public Map<String, Object> scanAll(Map<String, Object> body) {
        return createTask("SCAN", body == null ? Map.of() : body, null);
    }

    private void submitExecute(long taskId) {
        try {
            executor.submit(() -> {
                try {
                    executeTask(taskId);
                } catch (Exception ex) {
                    log.warn("Discovery task {} execution failed: {}", taskId, ex.getMessage());
                    try {
                        Map<String, Object> row = repo.taskRowById(taskId);
                        repo.finishTask(taskId, "FAILED",
                                num(row == null ? null : row.get("total_count")),
                                num(row == null ? null : row.get("succeeded_count")),
                                num(row == null ? null : row.get("undiscoverable_count")),
                                num(row == null ? null : row.get("failed_count")) + 1,
                                num(row == null ? null : row.get("skipped_count")),
                                "任务执行异常: " + ex.getMessage(), System.currentTimeMillis());
                    } catch (Exception ignored) {
                    }
                }
            });
        } catch (Exception ex) {
            log.warn("Failed to submit discovery task {}: {}", taskId, ex.getMessage());
        }
    }

    private int populateItems(long taskId, Map<String, Object> scope) {
        String ns = FeatureJson.string(scope.get("namespace"), "");
        String selector = FeatureJson.string(scope.get("label_selector"), "");
        List<Map<String, Object>> pods = ruleService.fetchLivePods(ns.isBlank() ? null : ns, selector.isBlank() ? null : selector);
        List<Map<String, Object>> rules = enabledRules(scope);
        List<Object> nsFilter = FeatureJson.asList(scope.get("namespaces"));
        String podUidFilter = FeatureJson.string(scope.get("pod_uid"), "");
        String workloadFilter = FeatureJson.string(scope.get("workload_name"), "");

        int count = 0;
        for (Map<String, Object> pod : pods) {
            if (count >= MAX_ITEMS_PER_TASK) {
                break;
            }
            String pns = FeatureJson.string(pod.get("namespace"), "");
            if (!nsFilter.isEmpty() && !nsFilter.contains(pns)) {
                continue;
            }
            String phase = FeatureJson.string(pod.get("phase"), "Running");
            if (!podUidFilter.isBlank() && podUidFilter.equals(FeatureJson.string(pod.get("uid"), ""))) {
                // explicit target allowed regardless of phase
            } else if ("Succeeded".equals(phase) || "Failed".equals(phase)) {
                continue;
            }
            if (!podUidFilter.isBlank() && !podUidFilter.equals(FeatureJson.string(pod.get("uid"), ""))) {
                continue;
            }
            if (!workloadFilter.isBlank() && !workloadFilter.equals(FeatureJson.string(pod.get("workload_name"), ""))) {
                continue;
            }
            Map<String, Object> matchedRule = bestRuleForPod(rules, pod);
            String uid = FeatureJson.string(pod.get("uid"), pns + "/" + FeatureJson.string(pod.get("name"), ""));
            String itemKey = uid + ":" + (matchedRule == null ? "0" : String.valueOf(matchedRule.get("id")));
            try {
                repo.insertItem(taskId, pod, matchedRule, itemKey);
                count++;
            } catch (Exception ex) {
                log.debug("Skip duplicate/invalid item insert: {}", ex.getMessage());
            }
        }
        return count;
    }

    public void executeTask(long taskId) {
        if (!runningTasks.add(taskId)) {
            return;
        }
        try {
            doExecuteTask(taskId);
        } finally {
            runningTasks.remove(taskId);
        }
    }

    private void doExecuteTask(long taskId) {
        Map<String, Object> task = repo.taskRowById(taskId);
        if (task == null) {
            return;
        }
        String st = FeatureJson.string(task.get("status"), "");
        if (!List.of("PENDING", "RUNNING").contains(st)) {
            return;
        }
        long now = System.currentTimeMillis();
        repo.markTaskRunning(taskId, now);

        List<Map<String, Object>> pending = new ArrayList<>();
        for (Map<String, Object> item : repo.pendingItemRows(taskId)) {
            Long nextRetry = item.get("next_retry_at_ms") == null ? null : ((Number) item.get("next_retry_at_ms")).longValue();
            if (nextRetry == null || nextRetry <= now) {
                pending.add(item);
            }
        }
        if (pending.isEmpty()) {
            finalizeTask(taskId, "");
            return;
        }

        Map<String, Object> scope = FeatureJson.map(FeatureJson.string(task.get("scope_json"), "{}"));
        String ns = FeatureJson.string(scope.get("namespace"), "");
        String selector = FeatureJson.string(scope.get("label_selector"), "");
        List<Map<String, Object>> pods;
        try {
            pods = ruleService.fetchLivePods(ns.isBlank() ? null : ns, selector.isBlank() ? null : selector);
        } catch (Exception ex) {
            repo.finishTask(taskId, "FAILED", pending.size(), 0, 0, pending.size(), 0,
                    "获取 Pod 快照失败: " + ex.getMessage(), System.currentTimeMillis());
            return;
        }
        Map<String, Map<String, Object>> byUid = new HashMap<>();
        Map<String, Map<String, Object>> byNsName = new HashMap<>();
        for (Map<String, Object> p : pods) {
            byUid.put(FeatureJson.string(p.get("uid"), ""), p);
            byNsName.put(FeatureJson.string(p.get("namespace"), "") + "/" + FeatureJson.string(p.get("name"), ""), p);
        }
        List<Map<String, Object>> rules = enabledRules(scope);
        boolean force = FeatureJson.bool(scope.get("force"), false);

        int workers = Math.min(4, Math.max(1, pending.size()));
        ExecutorService pool = Executors.newFixedThreadPool(workers, r -> {
            Thread t = new Thread(r, "kp-discovery-item");
            t.setDaemon(true);
            return t;
        });
        List<Callable<String>> callables = new ArrayList<>();
        for (Map<String, Object> item : pending) {
            callables.add(() -> processItem(item, byUid, byNsName, rules, force));
        }
        try {
            pool.invokeAll(callables);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            log.warn("Discovery task {} interrupted", taskId);
        } finally {
            pool.shutdownNow();
        }
        finalizeTask(taskId, "");
    }

    private String processItem(Map<String, Object> item, Map<String, Map<String, Object>> byUid,
                               Map<String, Map<String, Object>> byNsName,
                               List<Map<String, Object>> rules, boolean force) {
        long itemId = ((Number) item.get("id")).longValue();
        String podUid = FeatureJson.string(item.get("pod_uid"), "");
        String ns = FeatureJson.string(item.get("namespace"), "");
        String podName = FeatureJson.string(item.get("pod_name"), "");
        long now = System.currentTimeMillis();
        Map<String, Object> pod = byUid.get(podUid);
        if (pod == null) {
            pod = byNsName.get(ns + "/" + podName);
        }
        if (pod == null) {
            repo.finishItem(itemId, "FAILED", null, "Pod 已不在集群中", null, now);
            return "FAILED";
        }
        repo.markItemRunning(itemId, now);
        String fingerprint = FeatureJson.string(pod.get("metadata_fingerprint"), "");
        Map<String, Object> existing = repo.profileRowByPodUid(FeatureJson.string(pod.get("uid"), podUid));
        if (!force && existing != null && fingerprint.equals(FeatureJson.string(existing.get("metadata_fingerprint"), ""))
                && !"UNDISCOVERABLE".equals(existing.get("discovery_status"))) {
            repo.touchProfileLastSeen(((Number) existing.get("id")).longValue(), now);
            repo.finishItem(itemId, "SKIPPED", ((Number) existing.get("id")).longValue(), "", null, now);
            return "SKIPPED";
        }

        try {
            Map<String, Object> rule = bestRuleForPod(rules, pod);
            Map<String, Object> result;
            if (rule != null) {
                result = engine.discover(rule, pod, null);
            } else {
                result = engine.undiscoveredProfile(pod, false);
            }
            Map<String, Object> profile = FeatureJson.asMap(result.get("profile"));
            if (profile.isEmpty()) {
                profile = minimalFallbackProfile(pod);
            }
            long profileId = profileStore.upsertProfile(profile, pod);
            String appType = FeatureJson.string(profile.get("app_type"), "UNKNOWN");
            boolean discovered = "DISCOVERED".equals(profile.get("discovery_status")) || !"UNKNOWN".equalsIgnoreCase(appType);
            if (discovered) {
                jdbc.update("UPDATE service_profiles SET discovery_status='DISCOVERED' WHERE id=?", profileId);
                repo.finishItem(itemId, "SUCCEEDED", profileId, "", null, now);
                return "SUCCEEDED";
            }
            long attempt = num(item.get("attempt"), 0) + 1L;
            Long nextRetry = attempt < 3 ? now + attempt * 60_000L : null;
            repo.finishItem(itemId, "UNDISCOVERABLE", profileId, "未匹配到内置或自定义规则，画像标记为 UNKNOWN", nextRetry, now);
            return "UNDISCOVERABLE";
        } catch (Exception ex) {
            String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            boolean forbidden = msg.contains("script_forbidden") || msg.contains("白名单");
            long attempt = num(item.get("attempt"), 0) + 1L;
            Long nextRetry = (!forbidden && attempt < 3) ? now + attempt * 60_000L : null;
            repo.finishItem(itemId, "FAILED", null, msg, nextRetry, now);
            return "FAILED";
        }
    }

    private void finalizeTask(long taskId, String extraError) {
        List<Map<String, Object>> counts = jdbc.queryForList(
                "SELECT status, COUNT(*) AS c FROM service_discovery_items WHERE task_id = ? GROUP BY status", taskId);
        Map<String, Long> byStatus = new HashMap<>();
        long total = 0;
        for (Map<String, Object> r : counts) {
            long c = FeatureJson.longValue(r.get("c"), 0L);
            byStatus.put(String.valueOf(r.get("status")), c);
            total += c;
        }
        long succ = byStatus.getOrDefault("SUCCEEDED", 0L);
        long undisc = byStatus.getOrDefault("UNDISCOVERABLE", 0L);
        long failed = byStatus.getOrDefault("FAILED", 0L);
        long skipped = byStatus.getOrDefault("SKIPPED", 0L);
        long pending = byStatus.getOrDefault("PENDING", 0L) + byStatus.getOrDefault("RUNNING", 0L);
        String status;
        if (pending > 0) {
            status = "PARTIAL_FAILED";
        } else if (failed == 0 && undisc == 0) {
            status = "SUCCESS";
        } else if (succ + skipped > 0) {
            status = "PARTIAL_FAILED";
        } else {
            status = "FAILED";
        }
        repo.finishTask(taskId, status, (int) total, (int) succ, (int) undisc, (int) failed, (int) skipped,
                extraError, System.currentTimeMillis());
    }

    private Map<String, Object> minimalFallbackProfile(Map<String, Object> pod) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("pod_uid", pod.get("uid"));
        p.put("namespace", pod.get("namespace"));
        p.put("pod_name", pod.get("name"));
        p.put("node_name", pod.get("node_name"));
        p.put("workload_kind", pod.get("workload_kind"));
        p.put("workload_name", pod.get("workload_name"));
        p.put("app_type", "UNKNOWN");
        p.put("component_type", "unknown");
        p.put("ports", pod.get("ports"));
        p.put("labels", pod.get("labels"));
        p.put("annotations", pod.get("annotations"));
        p.put("metadata_fingerprint", pod.get("metadata_fingerprint"));
        p.put("discovery_status", "UNDISCOVERABLE");
        p.put("confidence", "LOW");
        return p;
    }

    private List<Map<String, Object>> enabledRules(Map<String, Object> scope) {
        Long ruleId = scope.get("rule_id") == null ? null : FeatureJson.longValue(scope.get("rule_id"), 0L);
        String ruleKey = FeatureJson.string(scope.get("rule_key"), "");
        List<Map<String, Object>> rules = new ArrayList<>();
        for (Map<String, Object> row : repo.queryRuleRows(null, null, "PUBLISHED", true)) {
            if (ruleId != null && ruleId > 0 && FeatureJson.longValue(row.get("id"), 0L) != ruleId) {
                continue;
            }
            if (!ruleKey.isBlank() && !ruleKey.equals(row.get("rule_key"))) {
                continue;
            }
            rules.add(repo.toRuleMap(row));
        }
        rules.sort(Comparator.comparingInt(r -> FeatureJson.integer(r.get("priority"), 100)));
        return rules;
    }

    private Map<String, Object> bestRuleForPod(List<Map<String, Object>> rules, Map<String, Object> pod) {
        for (Map<String, Object> rule : rules) {
            try {
                if (engine.match(rule, pod).matched()) {
                    return rule;
                }
            } catch (Exception ex) {
                log.debug("Rule {} match evaluation error: {}", rule.get("id"), ex.getMessage());
            }
        }
        return null;
    }

    @Scheduled(fixedDelayString = "${kubepilot.observability.discovery-scan-interval-ms:15000}")
    public void scheduledDiscovery() {
        if (!scheduledRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            long now = System.currentTimeMillis();
            if (properties.isDiscoveryAutoScanEnabled()) {
                incrementalAutoDiscover(now);
            }
            for (Long taskId : repo.taskIdsWithDueAutoRetry(now, 10)) {
                jdbc.update("UPDATE service_discovery_tasks SET status='PENDING' WHERE id=? AND status IN ('SUCCESS','PARTIAL_FAILED','FAILED')", taskId);
                submitExecute(taskId);
            }
        } catch (Exception ex) {
            log.warn("Scheduled discovery failed: {}", ex.getMessage());
        } finally {
            scheduledRunning.set(false);
        }
    }

    private void incrementalAutoDiscover(long now) {
        List<Map<String, Object>> pods = ruleService.fetchLivePods(null, null);
        List<Map<String, Object>> rules = enabledRules(Map.of());
        Set<String> liveUids = ConcurrentHashMap.newKeySet();
        for (Map<String, Object> p : pods) {
            String uid = FeatureJson.string(p.get("uid"), "");
            if (!uid.isEmpty()) {
                liveUids.add(uid);
            }
        }
        Set<String> knownFingerprints = ConcurrentHashMap.newKeySet();
        for (Map<String, Object> row : repo.allProfileRows()) {
            String uid = FeatureJson.string(row.get("pod_uid"), "");
            if (!liveUids.contains(uid)) {
                repo.deleteProfileById(((Number) row.get("id")).longValue());
            } else {
                repo.touchProfileLastSeen(((Number) row.get("id")).longValue(), now);
                knownFingerprints.add(uid + ":" + FeatureJson.string(row.get("metadata_fingerprint"), ""));
            }
        }
        int processed = 0;
        for (Map<String, Object> pod : pods) {
            if (processed >= 50) {
                break;
            }
            String phase = FeatureJson.string(pod.get("phase"), "Running");
            if ("Succeeded".equals(phase) || "Failed".equals(phase)) {
                continue;
            }
            String uid = FeatureJson.string(pod.get("uid"), "");
            if (uid.isEmpty()) {
                continue;
            }
            String fp = FeatureJson.string(pod.get("metadata_fingerprint"), "");
            if (knownFingerprints.contains(uid + ":" + fp)) {
                continue;
            }
            try {
                Map<String, Object> rule = bestRuleForPod(rules, pod);
                Map<String, Object> result = rule != null ? engine.discover(rule, pod, null) : engine.undiscoveredProfile(pod, false);
                Map<String, Object> profile = FeatureJson.asMap(result.get("profile"));
                if (!profile.isEmpty()) {
                    profileStore.upsertProfile(profile, pod);
                    processed++;
                }
            } catch (Exception ex) {
                log.debug("Auto-discover pod {} failed: {}", pod.get("name"), ex.getMessage());
            }
        }
    }

    private static int num(Object o) {
        return o instanceof Number n ? n.intValue() : FeatureJson.integer(o, 0);
    }

    private static long num(Object o, long fallback) {
        return FeatureJson.longValue(o, fallback);
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
