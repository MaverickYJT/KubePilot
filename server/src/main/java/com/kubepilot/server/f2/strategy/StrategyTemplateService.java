package com.kubepilot.server.f2.strategy;

import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.observability.FeatureAudit;
import com.kubepilot.server.observability.FeatureJson;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class StrategyTemplateService {
    private final StrategyRepository repo;
    private final JdbcTemplate jdbc;
    private final FeatureAudit audit;

    public StrategyTemplateService(StrategyRepository repo, JdbcTemplate jdbc, FeatureAudit audit) {
        this.repo = repo;
        this.jdbc = jdbc;
        this.audit = audit;
    }

    public Map<String, Object> listTemplates(Map<String, String> params) {
        List<Map<String, Object>> rows = repo.queryTemplateRows(params.get("component_type"), params.get("status"));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(repo.toTemplateMap(r));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        out.put("page", 1);
        out.put("page_size", Math.max(items.size(), 1));
        return out;
    }

    public Map<String, Object> getTemplate(long id) {
        Map<String, Object> row = repo.templateRowById(id);
        if (row == null) {
            throw FeatureException.notFound("策略模板不存在: " + id);
        }
        return repo.toTemplateMap(row);
    }

    public Map<String, Object> createTemplate(Map<String, Object> body) {
        String key = FeatureJson.string(body.get("template_key"), "").trim();
        if (!key.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{1,127}")) {
            throw FeatureException.badRequest("template_key 必填，仅允许字母数字与 . _ -（2-128 字符）");
        }
        Map<String, Object> norm = normalize(body, key, repo.maxTemplateVersion(key) + 1);
        norm.put("status", "DRAFT");
        norm.put("digest", digestOf(norm));
        try {
            long id = repo.insertTemplate(norm);
            audit.success("CREATE", "STRATEGY_TEMPLATE", key, null, body, Map.of("id", id));
            return getTemplate(id);
        } catch (DuplicateKeyException ex) {
            throw FeatureException.conflict("模板标识与版本已存在: " + key);
        }
    }

    public Map<String, Object> updateTemplate(long id, Map<String, Object> body) {
        Map<String, Object> row = repo.templateRowById(id);
        if (row == null) {
            throw FeatureException.notFound("策略模板不存在: " + id);
        }
        if (!"DRAFT".equals(row.get("status"))) {
            throw FeatureException.conflict("仅 DRAFT 状态模板允许直接修改，请通过草稿版本创建新版本");
        }
        Map<String, Object> merged = new LinkedHashMap<>(repo.toTemplateMap(row));
        merged.putAll(body);
        Map<String, Object> norm = normalize(merged, FeatureJson.string(row.get("template_key"), ""), FeatureJson.integer(row.get("version"), 1));
        norm.put("digest", digestOf(norm));
        repo.updateDraftTemplate(id, norm);
        audit.success("UPDATE", "STRATEGY_TEMPLATE", FeatureJson.string(row.get("template_key"), ""), null, body, Map.of("id", id));
        return getTemplate(id);
    }

    public Map<String, Object> createDraft(long id, Map<String, Object> overrides) {
        Map<String, Object> row = repo.templateRowById(id);
        if (row == null) {
            throw FeatureException.notFound("策略模板不存在: " + id);
        }
        String key = FeatureJson.string(row.get("template_key"), "");
        Map<String, Object> src = new LinkedHashMap<>(repo.toTemplateMap(row));
        if (overrides != null) {
            src.putAll(overrides);
        }
        Map<String, Object> norm = normalize(src, key, repo.maxTemplateVersion(key) + 1);
        norm.put("status", "DRAFT");
        norm.put("builtin", false);
        norm.put("digest", digestOf(norm));
        long newId = repo.insertTemplate(norm);
        audit.success("CREATE", "STRATEGY_TEMPLATE_DRAFT", key, null, overrides, Map.of("id", newId, "version", norm.get("version")));
        return getTemplate(newId);
    }

    public Map<String, Object> publishTemplate(long id) {
        Map<String, Object> row = repo.templateRowById(id);
        if (row == null) {
            throw FeatureException.notFound("策略模板不存在: " + id);
        }
        if ("PUBLISHED".equals(row.get("status"))) {
            return getTemplate(id);
        }
        Map<String, Object> map = repo.toTemplateMap(row);
        Map<String, Object> norm = normalize(map, FeatureJson.string(row.get("template_key"), ""), FeatureJson.integer(row.get("version"), 1));
        String digest = digestOf(norm);
        long now = System.currentTimeMillis();
        jdbc.update("UPDATE service_strategy_templates SET status='ARCHIVED' WHERE template_key = ? AND status = 'PUBLISHED' AND id <> ?",
                row.get("template_key"), id);
        repo.publishTemplateRow(id, digest, now);
        audit.success("PUBLISH", "STRATEGY_TEMPLATE", FeatureJson.string(row.get("template_key"), ""), null,
                Map.of("id", id), Map.of("version", row.get("version"), "digest", digest));
        return getTemplate(id);
    }

    public Map<String, Object> exportTemplate(long id) {
        Map<String, Object> map = getTemplate(id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", "StrategyTemplate");
        out.put("api_version", "kubepilot.io/v1");
        out.put("template_key", map.get("template_key"));
        out.put("version", map.get("version"));
        out.put("name", map.get("name"));
        out.put("component_type", map.get("component_type"));
        out.put("scrape_config", map.get("scrape_config"));
        out.put("alert_config", map.get("alert_config"));
        out.put("metric_definitions", map.get("metric_definitions"));
        out.put("digest", map.get("digest"));
        return out;
    }

    public Map<String, Object> importTemplate(Map<String, Object> body) {
        Map<String, Object> payload = body.get("template") instanceof Map<?, ?> ? FeatureJson.asMap(body.get("template")) : body;
        String key = FeatureJson.string(payload.get("template_key"), "").trim();
        Map<String, Object> norm = normalize(payload, key, repo.maxTemplateVersion(key) + 1);
        norm.put("status", "DRAFT");
        norm.put("builtin", false);
        norm.put("digest", digestOf(norm));
        long id = repo.insertTemplate(norm);
        audit.success("IMPORT", "STRATEGY_TEMPLATE", key, null, Map.of("template_key", key), Map.of("id", id));
        return getTemplate(id);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> normalize(Map<String, Object> body, String key, int version) {
        if (key == null || !key.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{1,127}")) {
            throw FeatureException.badRequest("template_key 不合法: " + key);
        }
        String name = FeatureJson.string(body.get("name"), "").trim();
        if (name.isEmpty() || name.length() > 128) {
            throw FeatureException.badRequest("模板名称必填且长度不超过 128");
        }
        Map<String, Object> scrape = FeatureJson.asMap(body.get("scrape_config"));
        Map<String, Object> alert = FeatureJson.asMap(body.get("alert_config"));
        List<Map<String, Object>> defs = new ArrayList<>();
        for (Object o : FeatureJson.asList(body.get("metric_definitions"))) {
            Map<String, Object> d = new LinkedHashMap<>(FeatureJson.asMap(o));
            String code = FeatureJson.string(d.get("code"), "").trim();
            String promql = FeatureJson.string(d.get("promql_template"), "").trim();
            if (code.isEmpty() || promql.isEmpty()) {
                throw FeatureException.badRequest("metric_definitions 每项必须包含 code 与 promql_template");
            }
            d.put("code", code);
            d.put("title", FeatureJson.string(d.get("title"), code));
            d.put("unit", FeatureJson.string(d.get("unit"), "count"));
            d.put("promql_template", promql);
            defs.add(d);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("template_key", key);
        out.put("version", version);
        out.put("name", name);
        out.put("component_type", FeatureJson.string(body.get("component_type"), "*"));
        out.put("scrape_config", scrape);
        out.put("alert_config", alert);
        out.put("metric_definitions", defs);
        out.put("builtin", FeatureJson.bool(body.get("builtin"), false));
        return out;
    }

    private String digestOf(Map<String, Object> norm) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("template_key", norm.get("template_key"));
        d.put("version", norm.get("version"));
        d.put("name", norm.get("name"));
        d.put("component_type", norm.get("component_type"));
        d.put("scrape_config", norm.get("scrape_config"));
        d.put("alert_config", norm.get("alert_config"));
        d.put("metric_definitions", norm.get("metric_definitions"));
        return FeatureJson.digest(d);
    }

    public void seedBuiltinTemplates() {
        long now = System.currentTimeMillis();
        for (Map<String, Object> spec : builtinTemplateSpecs()) {
            String key = FeatureJson.string(spec.get("template_key"), "");
            if (!repo.queryTemplateRows(null, "PUBLISHED").stream()
                    .anyMatch(r -> key.equals(r.get("template_key")))) {
                spec.put("version", 1);
                spec.put("status", "PUBLISHED");
                spec.put("builtin", true);
                spec.put("created_at_ms", now);
                spec.put("published_at_ms", now);
                spec.put("digest", FeatureJson.digest(Map.of(
                        "template_key", spec.get("template_key"),
                        "metric_definitions", spec.get("metric_definitions"))));
                try {
                    repo.insertTemplate(spec);
                } catch (DuplicateKeyException ignored) {
                    // already seeded concurrently
                } catch (Exception e) {
                    org.slf4j.LoggerFactory.getLogger(StrategyTemplateService.class)
                            .warn("Failed to seed builtin template {}: {}", key, e.getMessage());
                }
            }
        }
    }

    public static List<Map<String, Object>> builtinTemplateSpecs() {
        List<Map<String, Object>> list = new ArrayList<>();
        list.add(templateSpec("jvm-standard", "JVM 标准监控模板", "JAVA",
                Map.of("path", "/actuator/prometheus", "interval", "30s", "timeout", "10s", "scheme", "http"),
                List.of(
                        metric("jvm_memory_used_bytes", "JVM 堆/非堆内存占用", "bytes", "sum by (pod) (jvm_memory_used_bytes{selector})"),
                        metric("jvm_memory_max_bytes", "JVM 内存上限", "bytes", "sum by (pod) (jvm_memory_max_bytes{selector})"),
                        metric("jvm_gc_pause_rate", "JVM GC 暂停速率", "seconds", "sum by (pod) (rate(jvm_gc_pause_seconds_count{selector}[5m]))"),
                        metric("jvm_threads_live", "JVM 活跃线程数", "count", "jvm_threads_live_threads{selector}",
                                List.of("jvm_threads_current{selector}", "jvm_threads_live{selector}")),
                        metric("process_cpu_usage", "进程 CPU 使用率", "cores", "sum by (pod) (rate(process_cpu_seconds_total{selector}[5m]))"),
                        metric("http_server_requests_rate", "HTTP 请求速率", "count", "sum by (pod) (rate(http_server_requests_seconds_count{selector}[5m]))"),
                        metric("http_server_requests_p95", "HTTP 请求 P95 耗时", "seconds",
                                "histogram_quantile(0.95, sum by (pod, le) (rate(http_server_requests_seconds_bucket{selector}[5m])))")
                )));
        list.add(templateSpec("tongweb-standard", "TongWeb 监控模板", "TONGWEB",
                Map.of("path", "/metrics", "interval", "30s", "timeout", "10s", "scheme", "http"),
                List.of(
                        metric("jvm_memory_used_bytes", "JVM 内存占用", "bytes", "sum by (pod) (jvm_memory_used_bytes{selector})"),
                        metric("jvm_gc_pause_rate", "JVM GC 暂停速率", "seconds", "sum by (pod) (rate(jvm_gc_pause_seconds_count{selector}[5m]))"),
                        metric("tongweb_threads_busy", "TongWeb 繁忙线程数", "count",
                                "tongweb_threads_busy{selector}",
                                List.of("sum by (pod) (tomcat_threads_busy_threads{selector})", "sum by (pod) (tongweb_thread_pool_busy{selector})", "tongweb_thread_pool_active{selector}")),
                        metric("tongweb_connections_current", "TongWeb 当前连接数", "count",
                                "tongweb_connections_current{selector}",
                                List.of("sum by (pod) (tomcat_connections_current_connections{selector})", "sum by (pod) (tongweb_connections_active{selector})")),
                        metric("tongweb_requests_rate", "TongWeb 请求速率", "count",
                                "sum by (pod) (rate(tongweb_request_count_total{selector}[5m]))",
                                List.of("sum by (pod) (rate(http_server_requests_seconds_count{selector}[5m]))", "sum by (pod) (rate(tongweb_requests_total{selector}[5m]))")),
                        metric("process_cpu_usage", "进程 CPU 使用率", "cores", "sum by (pod) (rate(process_cpu_seconds_total{selector}[5m]))")
                )));
        list.add(templateSpec("ths-standard", "THS 监控模板", "THS",
                Map.of("path", "/metrics", "interval", "30s", "timeout", "10s", "scheme", "http"),
                List.of(
                        metric("ths_requests_rate", "THS 请求速率", "count",
                                "sum by (pod) (rate(ths_http_requests_total{selector}[5m]))",
                                List.of("sum by (pod) (rate(ths_requests_total{selector}[5m]))", "sum by (pod) (rate(http_requests_total{selector}[5m]))")),
                        metric("ths_active_connections", "THS 活跃连接数", "count",
                                "ths_active_connections{selector}",
                                List.of("ths_connections_active{selector}", "sum by (pod) (ths_connections_current{selector})")),
                        metric("ths_threads_busy", "THS 工作线程繁忙数", "count",
                                "ths_worker_threads_busy{selector}",
                                List.of("ths_threads_busy{selector}", "ths_thread_pool_active_threads{selector}")),
                        metric("ths_error_rate", "THS 4xx/5xx 错误速率", "count",
                                "sum by (pod) (rate(ths_http_requests_total{selector,status=~\"4..|5..\"}[5m]))",
                                List.of("sum by (pod) (rate(ths_errors_total{selector}[5m]))")),
                        metric("process_cpu_usage", "进程 CPU 使用率", "cores", "sum by (pod) (rate(process_cpu_seconds_total{selector}[5m]))"),
                        metric("process_resident_memory_bytes", "进程常驻内存", "bytes", "sum by (pod) (process_resident_memory_bytes{selector})")
                )));
        list.add(templateSpec("http-generic", "通用 HTTP 服务监控模板", "*",
                Map.of("path", "/metrics", "interval", "30s", "timeout", "10s", "scheme", "http"),
                List.of(
                        metric("http_server_requests_rate", "HTTP 请求速率", "count", "sum by (pod) (rate(http_server_requests_seconds_count{selector}[5m]))"),
                        metric("process_cpu_usage", "进程 CPU 使用率", "cores", "sum by (pod) (rate(process_cpu_seconds_total{selector}[5m]))"),
                        metric("process_resident_memory_bytes", "进程常驻内存", "bytes", "sum by (pod) (process_resident_memory_bytes{selector})"),
                        metric("up", "抓取存活状态", "count", "up{selector}")
                )));
        return list;
    }

    private static Map<String, Object> templateSpec(String key, String name, String componentType,
                                                    Map<String, Object> scrape, List<Map<String, Object>> defs) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("template_key", key);
        m.put("name", name);
        m.put("component_type", componentType);
        m.put("scrape_config", scrape);
        m.put("alert_config", Map.of());
        m.put("metric_definitions", defs);
        return m;
    }

    private static Map<String, Object> metric(String code, String title, String unit, String promql) {
        return metric(code, title, unit, promql, List.of());
    }

    private static Map<String, Object> metric(String code, String title, String unit, String promql, List<String> fallbacks) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("title", title);
        m.put("unit", unit);
        m.put("promql_template", promql);
        if (!fallbacks.isEmpty()) {
            m.put("fallback_promql_templates", fallbacks);
        }
        return m;
    }
}
