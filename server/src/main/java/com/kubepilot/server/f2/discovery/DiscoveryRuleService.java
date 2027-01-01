package com.kubepilot.server.f2.discovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.kubepilot.server.client.CollectorClient;
import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.observability.FeatureAudit;
import com.kubepilot.server.observability.FeatureJson;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

@Service
public class DiscoveryRuleService {
    private static final List<String> PARSER_TYPES = List.of("regex", "json", "kv", "plain");

    private final DiscoveryRepository repo;
    private final ScriptPolicy scriptPolicy;
    private final DiscoveryEngine engine;
    private final CollectorClient collectorClient;
    private final FeatureAudit audit;

    public DiscoveryRuleService(DiscoveryRepository repo, ScriptPolicy scriptPolicy, DiscoveryEngine engine,
                                CollectorClient collectorClient, FeatureAudit audit) {
        this.repo = repo;
        this.scriptPolicy = scriptPolicy;
        this.engine = engine;
        this.collectorClient = collectorClient;
        this.audit = audit;
    }

    public static String normalizeAppType(Object v) {
        String s = FeatureJson.string(v, "UNKNOWN").trim().toUpperCase(Locale.ROOT).replace(' ', '_');
        if (s.isEmpty()) {
            return "UNKNOWN";
        }
        return switch (s) {
            case "SPRING_BOOT", "SPRINGBOOT", "SPRING_BOOT_APP" -> "SPRING";
            case "JAVA_GENERAL", "GENERIC_JAVA", "JVM" -> "JAVA";
            case "APACHE_TOMCAT", "CATAlINA" -> "TOMCAT";
            case "TONG_WEB", "TONGWEB_SERVER" -> "TONGWEB";
            case "THS5", "THS6", "THS-5", "THS-6", "THS5_", "THS6_" -> "THS";
            default -> s;
        };
    }

    public Map<String, Object> listRules(Map<String, String> filters) {
        String appType = emptyToNull(filters.get("app_type"));
        Boolean enabled = filters.get("enabled") == null || filters.get("enabled").isBlank()
                ? null : FeatureJson.bool(filters.get("enabled"), true);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : repo.queryRuleRows(appType, null, emptyToNull(filters.get("status")), enabled)) {
            Map<String, Object> m = repo.toRuleMap(row);
            String keyword = filters.get("keyword");
            if (keyword != null && !keyword.isBlank()) {
                String hay = (FeatureJson.string(m.get("name"), "") + " " + FeatureJson.string(m.get("rule_key"), "")).toLowerCase(Locale.ROOT);
                if (!hay.contains(keyword.toLowerCase(Locale.ROOT))) {
                    continue;
                }
            }
            items.add(m);
        }
        items.sort(Comparator.comparingInt(m -> FeatureJson.integer(m.get("priority"), 100)));
        int page = clamp(FeatureJson.integer(filters.get("page"), 1), 1, 100000);
        int pageSize = clamp(FeatureJson.integer(filters.get("page_size"), 20), 1, 200);
        int from = Math.min(items.size(), (page - 1) * pageSize);
        int to = Math.min(items.size(), from + pageSize);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", new ArrayList<>(items.subList(from, to)));
        out.put("total", items.size());
        out.put("page", page);
        out.put("page_size", pageSize);
        return out;
    }

    public Map<String, Object> getRule(long id) {
        Map<String, Object> row = repo.ruleRowById(id);
        if (row == null) {
            throw FeatureException.notFound("发现规则不存在: " + id);
        }
        return repo.toRuleMap(row);
    }

    public Map<String, Object> createRule(Map<String, Object> body) {
        Map<String, Object> norm = normalizeForSave(body, false);
        String ruleKey = FeatureJson.string(norm.get("rule_key"), "").trim();
        if (ruleKey.isEmpty()) {
            ruleKey = "custom-" + System.currentTimeMillis();
        }
        norm.put("rule_key", ruleKey);
        norm.put("status", "DRAFT");
        norm.put("enabled", body.get("enabled") == null || FeatureJson.bool(body.get("enabled"), true));
        norm.put("builtin", false);
        norm.put("version", repo.maxRuleVersion(ruleKey) + 1);
        long id;
        try {
            id = repo.insertRule(norm);
        } catch (DuplicateKeyException ex) {
            norm.put("version", repo.maxRuleVersion(ruleKey) + 1);
            id = repo.insertRule(norm);
        }
        audit.success("CREATE", "DISCOVERY_RULE", ruleKey, null, Map.of("name", norm.get("name")), Map.of("id", id));
        return getRule(id);
    }

    public Map<String, Object> updateRule(long id, Map<String, Object> body) {
        Map<String, Object> current = getRule(id);
        if (!"DRAFT".equals(current.get("status"))) {
            throw FeatureException.conflict("仅 DRAFT 状态的规则可编辑，请基于已发布规则创建新版本草稿");
        }
        Map<String, Object> merged = new LinkedHashMap<>(current);
        merged.putAll(body);
        Map<String, Object> norm = normalizeForSave(merged, false);
        norm.put("rule_key", current.get("rule_key"));
        norm.put("builtin", current.get("builtin"));
        repo.updateDraftRule(id, norm);
        audit.success("UPDATE", "DISCOVERY_RULE", String.valueOf(current.get("rule_key")), null, Map.of("id", id), Map.of("updated", true));
        return getRule(id);
    }

    public Map<String, Object> createDraft(long id, Map<String, Object> overrides) {
        Map<String, Object> source = getRule(id);
        Map<String, Object> merged = new LinkedHashMap<>(source);
        if (overrides != null) {
            for (String key : List.of("name", "app_type", "component_type", "priority", "match_conditions", "probes", "metadata_mapping", "fallback")) {
                if (overrides.get(key) != null) {
                    merged.put(key, overrides.get(key));
                }
            }
        }
        Map<String, Object> norm = normalizeForSave(merged, false);
        String ruleKey = FeatureJson.string(source.get("rule_key"), "custom");
        norm.put("rule_key", ruleKey);
        norm.put("version", repo.maxRuleVersion(ruleKey) + 1);
        norm.put("status", "DRAFT");
        norm.put("enabled", true);
        norm.put("builtin", source.get("builtin"));
        long newId = repo.insertRule(norm);
        audit.success("DRAFT", "DISCOVERY_RULE", ruleKey, null, Map.of("source_id", id), Map.of("id", newId));
        return getRule(newId);
    }

    public Map<String, Object> publishRule(long id) {
        Map<String, Object> current = getRule(id);
        Map<String, Object> norm = normalizeForSave(current, true);
        if (FeatureJson.asList(norm.get("probes")).isEmpty()) {
            throw FeatureException.badRequest("发布前至少需要配置一个探针");
        }
        String digest = FeatureJson.digest(norm);
        repo.archivePublishedByKey(String.valueOf(current.get("rule_key")), id);
        repo.updateDraftRule(id, norm);
        repo.publishRuleRow(id, digest, System.currentTimeMillis());
        repo.setRuleEnabled(id, true);
        audit.success("PUBLISH", "DISCOVERY_RULE", String.valueOf(current.get("rule_key")), null, Map.of("id", id), Map.of("digest", digest));
        return getRule(id);
    }

    public Map<String, Object> archiveRule(long id) {
        Map<String, Object> current = getRule(id);
        repo.archiveRule(id);
        audit.success("ARCHIVE", "DISCOVERY_RULE", String.valueOf(current.get("rule_key")), null, Map.of("id", id), Map.of("status", "ARCHIVED"));
        return getRule(id);
    }

    public Map<String, Object> setEnabled(long id, boolean enabled) {
        Map<String, Object> current = getRule(id);
        repo.setRuleEnabled(id, enabled);
        audit.success("UPDATE", "DISCOVERY_RULE", String.valueOf(current.get("rule_key")), null, Map.of("id", id), Map.of("enabled", enabled));
        return getRule(id);
    }

    public Map<String, Object> exportRule(long id) {
        Map<String, Object> r = getRule(id);
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : List.of("rule_key", "version", "name", "app_type", "component_type", "priority",
                "match_conditions", "probes", "metadata_mapping", "fallback")) {
            out.put(key, r.get(key));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> importRule(Map<String, Object> body) {
        Map<String, Object> payload = body;
        if (body.get("rule") instanceof Map<?, ?> rm) {
            payload = (Map<String, Object>) rm;
        } else if (body.get("data") instanceof Map<?, ?> dm && ((Map<?, ?>) body.get("data")).get("probes") != null) {
            payload = (Map<String, Object>) dm;
        }
        Map<String, Object> norm = normalizeForSave(payload, false);
        String baseKey = FeatureJson.string(norm.get("rule_key"), "").trim();
        if (baseKey.isEmpty()) {
            baseKey = "imported-" + System.currentTimeMillis();
        }
        norm.put("rule_key", baseKey);
        norm.put("version", repo.maxRuleVersion(baseKey) + 1);
        norm.put("status", "DRAFT");
        norm.put("enabled", false);
        norm.put("builtin", false);
        long id = repo.insertRule(norm);
        audit.success("IMPORT", "DISCOVERY_RULE", baseKey, null, Map.of("version", norm.get("version")), Map.of("id", id));
        return getRule(id);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> preview(Map<String, Object> body) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<Map<String, Object>> probes = extractProbes(body);
        if (probes.isEmpty()) {
            warnings.add("未配置探针，匹配后将仅依赖元数据兜底");
        }
        List<Map<String, Object>> argvList = new ArrayList<>();
        List<Map<String, Object>> normProbes = new ArrayList<>();
        for (int i = 0; i < probes.size(); i++) {
            Map<String, Object> probe = probes.get(i);
            String name = FeatureJson.string(probe.get("name"), "probe-" + (i + 1));
            List<String> argv = null;
            try {
                argv = scriptPolicy.commandOf(probe);
                argvList.add(Map.of("name", name, "command", argv));
            } catch (Exception ex) {
                argvList.add(Map.of("name", name, "command", List.of()));
                errors.add("探针 " + name + " 脚本解析失败: " + ex.getMessage());
            }
            if (argv != null) {
                try {
                    scriptPolicy.validateCommand(argv);
                } catch (Exception ex) {
                    errors.add("探针 " + name + " 白名单拒绝: " + ex.getMessage());
                }
            }
            Map<String, Object> np = new LinkedHashMap<>(probe);
            np.put("name", name);
            if (argv != null) {
                np.put("command", argv);
            }
            String parser = FeatureJson.string(np.get("parser_type"), "regex").toLowerCase(Locale.ROOT);
            if (!PARSER_TYPES.contains(parser)) {
                errors.add("探针 " + name + " parser_type 不支持: " + parser);
            }
            np.put("parser_type", PARSER_TYPES.contains(parser) ? parser : "regex");
            np.put("mapping", FeatureJson.asMap(probe.get("mapping")));
            np.put("allow_failure", FeatureJson.bool(probe.get("allow_failure"), false));
            normProbes.add(np);
        }

        Map<String, Object> cond = FeatureJson.asMap(body.get("match_conditions"));
        validateCondRegexes(cond, errors);
        validateMappingRegexes(FeatureJson.asMap(body.get("metadata_mapping")), errors);

        Map<String, Object> normalized = new LinkedHashMap<>();
        normalized.put("name", FeatureJson.string(body.get("name"), "未命名规则"));
        normalized.put("app_type", normalizeAppType(body.get("app_type")));
        normalized.put("component_type", FeatureJson.string(body.get("component_type"), "custom"));
        normalized.put("priority", clamp(FeatureJson.integer(body.get("priority"), 100), 1, 100000));
        normalized.put("match_conditions", cond);
        normalized.put("probes", normProbes);
        normalized.put("metadata_mapping", FeatureJson.asMap(body.get("metadata_mapping")));
        Map<String, Object> fallback = new LinkedHashMap<>(FeatureJson.asMap(body.get("fallback")));
        fallback.putIfAbsent("enabled", true);
        normalized.put("fallback", fallback);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("valid", errors.isEmpty());
        out.put("errors", errors);
        out.put("warnings", warnings);
        out.put("matched_script_argv", argvList);
        out.put("normalized_rule", normalized);
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> testRule(Map<String, Object> body) {
        Map<String, Object> rule;
        if (body.get("rule_id") != null && !String.valueOf(body.get("rule_id")).isBlank()) {
            rule = getRule(FeatureJson.longValue(body.get("rule_id"), 0));
        } else if (body.get("rule") instanceof Map<?, ?> rm) {
            rule = new LinkedHashMap<>((Map<String, Object>) rm);
            rule.putIfAbsent("app_type", "UNKNOWN");
            rule.putIfAbsent("probes", extractProbes(rule));
            rule.putIfAbsent("fallback", Map.of("enabled", true));
        } else {
            throw FeatureException.badRequest("rule_id 或 rule 不能为空");
        }

        Map<String, Object> sample = body.get("sample") instanceof Map<?, ?> sm
                ? (Map<String, Object>) sm : null;
        Map<String, Object> pod = null;
        if (sample != null) {
            if (sample.get("pod") instanceof Map<?, ?> pm) {
                pod = (Map<String, Object>) pm;
            } else {
                pod = buildSamplePod(body, sample);
            }
        } else if (body.get("pod") instanceof Map<?, ?> pm) {
            pod = (Map<String, Object>) pm;
        } else {
            String ns = FeatureJson.string(body.get("namespace"), "");
            String podName = FeatureJson.string(body.get("pod_name"), "");
            if (ns.isBlank() || podName.isBlank()) {
                throw FeatureException.badRequest("请提供 sample 离线样本，或提供 namespace + pod_name 进行集群实测");
            }
            pod = findLivePod(ns, podName);
            if (pod == null) {
                throw FeatureException.notFound("未找到指定 Pod: " + ns + "/" + podName);
            }
        }
        return engine.discover(rule, pod, sample);
    }

    public List<Map<String, Object>> fetchLivePods(String namespace, String labelSelector) {
        try {
            Map<String, String> params = new LinkedHashMap<>();
            if (namespace != null && !namespace.isBlank()) {
                params.put("namespace", namespace);
            }
            if (labelSelector != null && !labelSelector.isBlank()) {
                params.put("label_selector", labelSelector);
            }
            JsonNode resp = collectorClient.get("/internal/v1/observability/discovery/pods", params);
            List<Map<String, Object>> pods = new ArrayList<>();
            JsonNode itemsNode = resp == null ? null : resp.get("items");
            if (itemsNode != null && itemsNode.isArray()) {
                for (JsonNode n : itemsNode) {
                    pods.add(FeatureJson.asMap(FeatureJson.MAPPER.convertValue(n, Map.class)));
                }
            }
            return pods;
        } catch (Exception ex) {
            throw new FeatureException(502, "collector_unavailable", "无法从采集器获取 Pod 快照: " + ex.getMessage());
        }
    }

    private Map<String, Object> findLivePod(String ns, String podName) {
        for (Map<String, Object> p : fetchLivePods(ns, "")) {
            String name = FeatureJson.string(p.get("name"), FeatureJson.string(p.get("pod_name"), ""));
            if (podName.equals(name)) {
                return p;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> buildSamplePod(Map<String, Object> body, Map<String, Object> sample) {
        Map<String, Object> pod = new LinkedHashMap<>();
        Map<String, Object> meta = FeatureJson.asMap(sample.get("metadata"));
        pod.put("name", FeatureJson.string(meta.get("name"), FeatureJson.string(body.get("pod_name"), "sample-pod")));
        pod.put("namespace", FeatureJson.string(meta.get("namespace"), FeatureJson.string(body.get("namespace"), "default")));
        pod.put("labels", meta.getOrDefault("labels", Map.of("app", "sample")));
        pod.put("annotations", meta.getOrDefault("annotations", Map.of()));
        if (sample.get("containers") instanceof List<?> || meta.get("containers") instanceof List<?>) {
            pod.put("containers", sample.getOrDefault("containers", meta.get("containers")));
        } else {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("name", FeatureJson.string(sample.get("container"), "app"));
            c.put("image", FeatureJson.string(sample.get("image"), meta.get("image") == null ? "app:latest" : String.valueOf(meta.get("image"))));
            c.put("command", List.of());
            c.put("args", List.of());
            c.put("ports", List.of(Map.of("name", "http", "container_port", 8080, "port", 8080)));
            pod.put("containers", List.of(c));
        }
        return pod;
    }

    private Map<String, Object> normalizeForSave(Map<String, Object> body, boolean forPublish) {
        String name = FeatureJson.string(body.get("name"), "").trim();
        if (name.isEmpty() || name.length() > 128) {
            throw FeatureException.badRequest("规则名称必填且长度不超过 128");
        }
        Map<String, Object> cond = FeatureJson.asMap(body.get("match_conditions"));
        List<String> condErrors = new ArrayList<>();
        validateCondRegexes(cond, condErrors);
        if (!condErrors.isEmpty()) {
            throw FeatureException.badRequest(String.join("; ", condErrors));
        }
        Map<String, Object> mm = FeatureJson.asMap(body.get("metadata_mapping"));
        List<String> mmErrors = new ArrayList<>();
        validateMappingRegexes(mm, mmErrors);
        if (!mmErrors.isEmpty()) {
            throw FeatureException.badRequest(String.join("; ", mmErrors));
        }

        List<Map<String, Object>> probes = extractProbes(body);
        if (forPublish && probes.isEmpty()) {
            throw FeatureException.badRequest("规则至少需要一个探针才能发布");
        }
        List<Map<String, Object>> normProbes = new ArrayList<>();
        int idx = 0;
        for (Map<String, Object> p : probes) {
            idx++;
            Map<String, Object> probe = new LinkedHashMap<>();
            String pname = FeatureJson.string(p.get("name"), "probe-" + idx).trim();
            if (pname.isEmpty() || pname.length() > 64) {
                throw FeatureException.badRequest("探针名称长度须为 1..64 字符");
            }
            probe.put("name", pname);
            List<String> argv = scriptPolicy.validateCommand(scriptPolicy.commandOf(p));
            probe.put("command", argv);
            String parser = FeatureJson.string(p.get("parser_type"), "regex").trim().toLowerCase(Locale.ROOT);
            if (!PARSER_TYPES.contains(parser)) {
                throw FeatureException.badRequest("探针 " + pname + " parser_type 必须是 regex/json/kv/plain 之一");
            }
            probe.put("parser_type", parser);
            Map<String, Object> mapping = FeatureJson.asMap(p.get("mapping"));
            for (Map.Entry<String, Object> e : mapping.entrySet()) {
                if ("regex".equals(parser)) {
                    Object spec = e.getValue();
                    String regex = spec instanceof Map<?, ?> m ? FeatureJson.string(m.get("regex"), FeatureJson.string(m.get("pattern"), ""))
                            : FeatureJson.string(spec, "");
                    checkRegex(regex, 512, "探针 " + pname + " 字段 " + e.getKey() + " 正则非法: ");
                }
            }
            probe.put("mapping", mapping);
            probe.put("allow_failure", FeatureJson.bool(p.get("allow_failure"), false));
            if (p.get("container_name") != null) {
                probe.put("container_name", String.valueOf(p.get("container_name")));
            }
            probe.put("timeout_seconds", clamp(FeatureJson.integer(p.get("timeout_seconds"), 5), 1, 15));
            probe.put("max_output_bytes", clamp(FeatureJson.integer(p.get("max_output_bytes"), 65536), 1024, 262144));
            normProbes.add(probe);
        }

        Map<String, Object> fallback = new LinkedHashMap<>(FeatureJson.asMap(body.get("fallback")));
        fallback.put("enabled", FeatureJson.bool(fallback.get("enabled"), true));

        Map<String, Object> norm = new LinkedHashMap<>();
        norm.put("rule_key", FeatureJson.string(body.get("rule_key"), "").trim());
        norm.put("name", name);
        norm.put("app_type", normalizeAppType(body.get("app_type")));
        norm.put("component_type", FeatureJson.string(body.get("component_type"), "custom").trim().toLowerCase(Locale.ROOT));
        norm.put("priority", clamp(FeatureJson.integer(body.get("priority"), 100), 1, 100000));
        norm.put("match_conditions", cond);
        norm.put("probes", normProbes);
        norm.put("metadata_mapping", mm);
        norm.put("fallback", fallback);
        norm.put("published_at_ms", body.get("published_at_ms"));
        return norm;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> extractProbes(Map<String, Object> body) {
        Object raw = body.get("probes");
        if (raw == null && body.get("probes_json") instanceof String pj) {
            raw = FeatureJson.asList(pj);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : FeatureJson.asList(raw == null ? List.of() : raw)) {
            if (o instanceof Map<?, ?> m) {
                out.add(new LinkedHashMap<>((Map<String, Object>) m));
            } else if (o instanceof String s && !s.isBlank()) {
                out.add(new LinkedHashMap<>(Map.of("name", "script-" + (out.size() + 1), "script", s, "parser_type", "regex")));
            }
        }
        if (out.isEmpty() && body.get("script") instanceof String s && !s.isBlank()) {
            out.add(new LinkedHashMap<>(Map.of("name", "script-1", "script", s, "parser_type", "regex")));
        }
        return out;
    }

    private void validateCondRegexes(Map<String, Object> cond, List<String> errors) {
        for (String key : List.of("image_regex", "command_regex", "container_name_regex", "namespaces_regex", "command_or_image_regex")) {
            String val = FeatureJson.string(cond.get(key), "");
            if (!val.isEmpty()) {
                try {
                    checkRegex(val, 512, "");
                } catch (FeatureException ex) {
                    errors.add(key + " 正则非法或超长: " + ex.getMessage());
                }
            }
        }
        for (Map.Entry<String, Object> e : FeatureJson.asMap(cond.get("env_regex")).entrySet()) {
            try {
                checkRegex(String.valueOf(e.getValue()), 512, "");
            } catch (FeatureException ex) {
                errors.add("env_regex." + e.getKey() + " 正则非法: " + ex.getMessage());
            }
        }
    }

    private void validateMappingRegexes(Map<String, Object> mm, List<String> errors) {
        for (Map.Entry<String, Object> e : mm.entrySet()) {
            for (Object specObj : FeatureJson.asList(e.getValue() instanceof List<?> ? e.getValue() : List.of(e.getValue()))) {
                if (specObj instanceof Map<?, ?> m && m.get("regex") != null) {
                    try {
                        checkRegex(String.valueOf(m.get("regex")), 512, "");
                    } catch (FeatureException ex) {
                        errors.add("metadata_mapping." + e.getKey() + " 正则非法: " + ex.getMessage());
                    }
                }
            }
        }
    }

    private static void checkRegex(String regex, int maxLen, String prefix) {
        if (regex.length() > maxLen) {
            throw FeatureException.badRequest(prefix + "正则长度超过 " + maxLen);
        }
        try {
            Pattern.compile(regex);
        } catch (PatternSyntaxException ex) {
            throw FeatureException.badRequest(prefix + ex.getMessage());
        }
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static String emptyToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    public void seedBuiltinRules() {
        List<Map<String, Object>> specs = builtinSpecs();
        for (Map<String, Object> spec : specs) {
            String ruleKey = String.valueOf(spec.get("rule_key"));
            boolean exists = false;
            for (Map<String, Object> row : repo.queryRuleRows(null, null, null, null)) {
                String condJson = row.get("match_conditions_json") == null ? "" : String.valueOf(row.get("match_conditions_json"));
                if (ruleKey.equals(row.get("rule_key")) && "PUBLISHED".equals(row.get("status")) && !condJson.isBlank()) {
                    exists = true;
                    break;
                }
            }
            if (exists) {
                continue;
            }
            try {
                Map<String, Object> norm = normalizeForSave(spec, true);
                norm.put("rule_key", ruleKey);
                norm.put("version", repo.maxRuleVersion(ruleKey) + 1);
                norm.put("status", "PUBLISHED");
                norm.put("enabled", true);
                norm.put("builtin", true);
                norm.put("published_at_ms", System.currentTimeMillis());
                norm.put("digest", FeatureJson.digest(norm));
                long id = repo.insertRule(norm);
            } catch (DuplicateKeyException ignored) {
                // Concurrent instance already seeded this rule_key/version.
            } catch (Exception ex) {
                org.slf4j.LoggerFactory.getLogger(DiscoveryRuleService.class)
                        .warn("Failed to seed builtin discovery rule {}: {}", ruleKey, ex.getMessage());
            }
        }
    }

    private List<Map<String, Object>> builtinSpecs() {
        List<Map<String, Object>> list = new ArrayList<>();
        list.add(builtinSpec("builtin-ths", "THS 应用服务器", "THS", "ths", 10,
                Map.of("command_or_image_regex", "(?i)(\\bths\\d*\\b|tonghs|/ths|ths[-_])"),
                List.of(
                        probe("ths-version-env", "printenv THS_VERSION", "plain", Map.of("version", "plain")),
                        probe("java-version", "java -version", "regex", Map.of("jvm_version", Map.of("regex", "version \"([0-9][^\"]*)\"", "group", 1))),
                        probe("ps-args", "ps -eo args", "regex", Map.of("management_port", Map.of("regex", "(?:--server\\.port=|-Dserver\\.port=)(\\d{2,5})", "group", 1)))
                ),
                Map.of("version", List.of(Map.of("source", "env.THS_VERSION", "regex", "(.+)"), Map.of("source", "label.app.kubernetes.io/version", "regex", "(.+)")),
                        "management_port", Map.of("source", "env.MANAGEMENT_SERVER_PORT", "regex", "(\\d{2,5})")),
                Map.of("enabled", true, "app_type", "THS", "framework", "THS", "metrics_path", "/metrics")));

        list.add(builtinSpec("builtin-tongweb", "TongWeb 应用服务器", "TONGWEB", "tongweb", 20,
                Map.of("command_or_image_regex", "(?i)(tongweb|tong-web)"),
                List.of(
                        probe("tongweb-version-env", "printenv TONGWEB_VERSION", "plain", Map.of("version", "plain")),
                        probe("java-version", "java -version", "regex", Map.of("jvm_version", Map.of("regex", "version \"([0-9][^\"]*)\"", "group", 1))),
                        probe("server-port-env", "printenv SERVER_PORT", "plain", Map.of("management_port", "plain"))
                ),
                Map.of("version", List.of(Map.of("source", "env.TONGWEB_VERSION", "regex", "(.+)"), Map.of("source", "label.app.kubernetes.io/version", "regex", "(.+)")),
                        "management_port", Map.of("source", "env.SERVER_PORT", "regex", "(\\d{2,5})")),
                Map.of("enabled", true, "app_type", "TONGWEB", "framework", "TongWeb", "metrics_path", "/metrics")));

        list.add(builtinSpec("builtin-springboot", "Spring Boot 应用", "SPRING", "spring-boot", 30,
                Map.of("command_or_image_regex", "(?i)(spring[-_]?boot|\\.jar\\b)"),
                List.of(
                        probe("app-version-env", "printenv APP_VERSION", "plain", Map.of("version", "plain")),
                        probe("server-port-env", "printenv SERVER_PORT", "plain", Map.of("management_port", "plain")),
                        probe("java-version", "java -version", "regex", Map.of("jvm_version", Map.of("regex", "version \"([0-9][^\"]*)\"", "group", 1))),
                        probe("management-port-env", "printenv MANAGEMENT_SERVER_PORT", "plain", Map.of("management_port", "plain"))
                ),
                Map.of("version", List.of(Map.of("source", "label.app.kubernetes.io/version", "regex", "(.+)"), Map.of("source", "env.APP_VERSION", "regex", "(.+)")),
                        "management_port", List.of(Map.of("source", "env.MANAGEMENT_SERVER_PORT", "regex", "(\\d{2,5})"), Map.of("source", "env.SERVER_PORT", "regex", "(\\d{2,5})"))),
                Map.of("enabled", true, "app_type", "SPRING", "framework", "Spring Boot", "metrics_path", "/actuator/prometheus")));

        list.add(builtinSpec("builtin-tomcat", "Tomcat 应用服务器", "TOMCAT", "tomcat", 40,
                Map.of("command_or_image_regex", "(?i)(\\btomcat\\b|catalina|tomcat:)"),
                List.of(
                        probe("tomcat-version-env", "printenv TOMCAT_VERSION", "plain", Map.of("version", "plain")),
                        probe("java-version", "java -version", "regex", Map.of("jvm_version", Map.of("regex", "version \"([0-9][^\"]*)\"", "group", 1))),
                        probe("ps-args", "ps -eo args", "regex", Map.of("management_port", Map.of("regex", "(?:--server\\.port=|-Dserver\\.port=)(\\d{2,5})", "group", 1)))
                ),
                Map.of("version", Map.of("source", "label.app.kubernetes.io/version", "regex", "(.+)")),
                Map.of("enabled", true, "app_type", "TOMCAT", "framework", "Tomcat", "metrics_path", "/metrics")));

        list.add(builtinSpec("builtin-jvm-generic", "通用 Java/JVM 应用", "JAVA", "java", 90,
                Map.of("command_or_image_regex", "(?i)(\\bjava\\b|openjdk|jdk|jre)"),
                List.of(
                        probe("java-version", "java -version", "regex", Map.of("jvm_version", Map.of("regex", "version \"([0-9][^\"]*)\"", "group", 1))),
                        probe("ps-args", "ps -eo args", "regex", Map.of("port", Map.of("regex", "(?:--server\\.port=|-Dserver\\.port=)(\\d{2,5})", "group", 1))),
                        probe("app-version-env", "printenv APP_VERSION", "plain", Map.of("version", "plain"))
                ),
                Map.of("version", Map.of("source", "label.app.kubernetes.io/version", "regex", "(.+)")),
                Map.of("enabled", true, "allow_generic_java", true, "metrics_path", "/metrics")));
        return list;
    }

    private Map<String, Object> builtinSpec(String key, String name, String appType, String componentType, int priority,
                                            Map<String, Object> cond, List<Map<String, Object>> probes,
                                            Map<String, Object> mm, Map<String, Object> fallback) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rule_key", key);
        m.put("name", name);
        m.put("app_type", appType);
        m.put("component_type", componentType);
        m.put("priority", priority);
        m.put("match_conditions", cond);
        m.put("probes", probes);
        m.put("metadata_mapping", mm);
        m.put("fallback", fallback);
        return m;
    }

    private Map<String, Object> probe(String name, String script, String parser, Map<String, Object> mapping) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("name", name);
        p.put("script", script);
        p.put("parser_type", parser);
        p.put("mapping", mapping);
        p.put("allow_failure", true);
        p.put("timeout_seconds", 5);
        return p;
    }
}
