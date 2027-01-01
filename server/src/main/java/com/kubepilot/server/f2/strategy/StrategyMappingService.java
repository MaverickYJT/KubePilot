package com.kubepilot.server.f2.strategy;

import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.observability.FeatureAudit;
import com.kubepilot.server.observability.FeatureJson;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

@Service
public class StrategyMappingService {
    private final StrategyRepository repo;
    private final FeatureAudit audit;

    public StrategyMappingService(StrategyRepository repo, FeatureAudit audit) {
        this.repo = repo;
        this.audit = audit;
    }

    public Map<String, Object> listMappings(Map<String, String> params) {
        Boolean enabled = params.get("enabled") == null || params.get("enabled").isBlank()
                ? null : Boolean.parseBoolean(params.get("enabled"));
        List<Map<String, Object>> rows = repo.queryMappingRows(params.get("app_type"), enabled);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(repo.toMappingMap(r));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        out.put("page", 1);
        out.put("page_size", Math.max(items.size(), 1));
        return out;
    }

    public Map<String, Object> getMapping(long id) {
        Map<String, Object> row = repo.mappingRowById(id);
        if (row == null) {
            throw FeatureException.notFound("策略映射不存在: " + id);
        }
        return repo.toMappingMap(row);
    }

    public Map<String, Object> createMapping(Map<String, Object> body) {
        Map<String, Object> norm = normalize(body);
        try {
            long id = repo.insertMapping(norm);
            audit.success("CREATE", "STRATEGY_MAPPING", FeatureJson.string(norm.get("mapping_key"), ""), null, body, Map.of("id", id));
            return getMapping(id);
        } catch (DuplicateKeyException ex) {
            throw FeatureException.conflict("mapping_key 已存在: " + norm.get("mapping_key"));
        }
    }

    public Map<String, Object> updateMapping(long id, Map<String, Object> body) {
        Map<String, Object> row = repo.mappingRowById(id);
        if (row == null) {
            throw FeatureException.notFound("策略映射不存在: " + id);
        }
        Map<String, Object> merged = new LinkedHashMap<>(repo.toMappingMap(row));
        merged.putAll(body);
        Map<String, Object> norm = normalize(merged);
        repo.updateMappingRow(id, norm);
        audit.success("UPDATE", "STRATEGY_MAPPING", FeatureJson.string(norm.get("mapping_key"), ""), null, body, Map.of("id", id));
        return getMapping(id);
    }

    public Map<String, Object> deleteMapping(long id) {
        Map<String, Object> row = repo.mappingRowById(id);
        if (row == null) {
            throw FeatureException.notFound("策略映射不存在: " + id);
        }
        repo.deleteMappingRow(id);
        audit.success("DELETE", "STRATEGY_MAPPING", FeatureJson.string(row.get("mapping_key"), ""), null, Map.of("id", id), Map.of("deleted", true));
        return Map.of("deleted", true, "id", id);
    }

    public Map<String, Object> setEnabled(long id, boolean enabled) {
        if (repo.mappingRowById(id) == null) {
            throw FeatureException.notFound("策略映射不存在: " + id);
        }
        repo.setMappingEnabled(id, enabled);
        audit.success("UPDATE", "STRATEGY_MAPPING", String.valueOf(id), null, Map.of("enabled", enabled), Map.of("enabled", enabled));
        return getMapping(id);
    }

    private Map<String, Object> normalize(Map<String, Object> body) {
        String key = FeatureJson.string(body.get("mapping_key"), "").trim();
        if (!key.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{1,127}")) {
            throw FeatureException.badRequest("mapping_key 不合法");
        }
        String name = FeatureJson.string(body.get("name"), "").trim();
        if (name.isEmpty() || name.length() > 128) {
            throw FeatureException.badRequest("映射名称必填且长度不超过 128");
        }
        String appType = FeatureJson.string(body.get("app_type"), "*").trim();
        if (appType.isEmpty()) {
            appType = "*";
        }
        appType = appType.toUpperCase(java.util.Locale.ROOT);
        String frameworkRegex = FeatureJson.string(body.get("framework_regex"), "");
        String versionRegex = FeatureJson.string(body.get("version_regex"), "");
        for (String re : List.of(frameworkRegex, versionRegex)) {
            if (re.length() > 256) {
                throw FeatureException.badRequest("正则长度不能超过 256");
            }
            if (!re.isEmpty()) {
                try {
                    Pattern.compile(re);
                } catch (PatternSyntaxException ex) {
                    throw FeatureException.badRequest("正则表达式不合法: " + ex.getMessage());
                }
            }
        }
        long templateId = FeatureJson.longValue(body.get("strategy_template_id"), 0L);
        if (templateId <= 0 || repo.templateRowById(templateId) == null) {
            throw FeatureException.badRequest("指定的 strategy_template_id 不存在: " + templateId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mapping_key", key);
        out.put("version", 1);
        out.put("name", name);
        out.put("app_type", appType);
        out.put("framework_regex", frameworkRegex);
        out.put("version_regex", versionRegex);
        out.put("priority", FeatureJson.integer(body.get("priority"), 100));
        out.put("enabled", FeatureJson.bool(body.get("enabled"), true));
        out.put("strategy_template_id", templateId);
        out.put("params", FeatureJson.asMap(body.get("params")));
        out.put("builtin", FeatureJson.bool(body.get("builtin"), false));
        return out;
    }

    public Map<String, Object> selectMappingForProfile(Map<String, Object> profile) {
        String appType = FeatureJson.string(profile.get("app_type"), "UNKNOWN").toUpperCase(java.util.Locale.ROOT);
        if ("UNKNOWN".equals(appType)) {
            return null;
        }
        String framework = FeatureJson.string(profile.get("framework"), "");
        String version = FeatureJson.string(profile.get("version"), "");
        for (Map<String, Object> row : repo.queryMappingRows(null, true)) {
            Map<String, Object> m = repo.toMappingMap(row);
            String mApp = FeatureJson.string(m.get("app_type"), "*");
            if (!"*".equals(mApp) && !mApp.equalsIgnoreCase(appType)) {
                continue;
            }
            String fwRe = FeatureJson.string(m.get("framework_regex"), "");
            if (!fwRe.isEmpty()) {
                try {
                    if (framework.isEmpty() || !Pattern.compile(fwRe).matcher(framework).find()) {
                        continue;
                    }
                } catch (PatternSyntaxException e) {
                    continue;
                }
            }
            String verRe = FeatureJson.string(m.get("version_regex"), "");
            if (!verRe.isEmpty()) {
                try {
                    if (version.isEmpty() || !Pattern.compile(verRe).matcher(version).find()) {
                        continue;
                    }
                } catch (PatternSyntaxException e) {
                    continue;
                }
            }
            return m;
        }
        return null;
    }

    public void seedBuiltinMappings() {
        seedMappingIfAbsent("map-spring-jvm", "Spring Boot 默认绑定 JVM 模板", "SPRING", "", "", 10, "jvm-standard");
        seedMappingIfAbsent("map-java-jvm", "Java 应用默认绑定 JVM 模板", "JAVA", "", "", 20, "jvm-standard");
        seedMappingIfAbsent("map-tomcat-jvm", "Tomcat 默认绑定 JVM 模板", "TOMCAT", "", "", 30, "jvm-standard");
        seedMappingIfAbsent("map-tongweb", "TongWeb 默认绑定 TongWeb 模板", "TONGWEB", "", "", 15, "tongweb-standard");
        seedMappingIfAbsent("map-ths", "THS 默认绑定 THS 模板", "THS", "", "", 15, "ths-standard");
    }

    private void seedMappingIfAbsent(String key, String name, String appType, String fwRe, String verRe,
                                     int priority, String templateKey) {
        if (repo.mappingRowByKey(key) != null) {
            return;
        }
        Map<String, Object> tpl = repo.latestPublishedByKey(templateKey);
        if (tpl == null) {
            return;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mapping_key", key);
        m.put("version", 1);
        m.put("name", name);
        m.put("app_type", appType);
        m.put("framework_regex", fwRe);
        m.put("version_regex", verRe);
        m.put("priority", priority);
        m.put("enabled", true);
        m.put("strategy_template_id", tpl.get("id"));
        m.put("params", Map.of());
        m.put("builtin", true);
        try {
            repo.insertMapping(m);
        } catch (DuplicateKeyException ignored) {
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(StrategyMappingService.class)
                    .warn("Failed to seed builtin mapping {}: {}", key, e.getMessage());
        }
    }
}
