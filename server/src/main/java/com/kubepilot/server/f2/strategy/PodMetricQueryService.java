package com.kubepilot.server.f2.strategy;

import com.fasterxml.jackson.databind.JsonNode;
import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.error.PrometheusUnavailableException;
import com.kubepilot.server.integration.PrometheusClient;
import com.kubepilot.server.observability.FeatureJson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class PodMetricQueryService {
    private static final Logger log = LoggerFactory.getLogger(PodMetricQueryService.class);

    private final StrategyRepository repo;
    private final PrometheusClient prometheusClient;

    public PodMetricQueryService(StrategyRepository repo, PrometheusClient prometheusClient) {
        this.repo = repo;
        this.prometheusClient = prometheusClient;
    }

    public Map<String, Object> query(Map<String, String> params) {
        String ns = FeatureJson.string(params.get("namespace"), "").trim();
        if (ns.isEmpty()) {
            throw FeatureException.badRequest("namespace 不能为空");
        }
        String podUid = FeatureJson.string(params.get("pod_uid"), "").trim();
        String podName = FeatureJson.string(params.get("pod_name"), "").trim();
        if (podUid.isEmpty() && podName.isEmpty()) {
            throw FeatureException.badRequest("pod_name 与 pod_uid 至少提供一个");
        }
        String code = FeatureJson.string(params.get("metric_code"), "").trim();
        if (code.isEmpty()) {
            throw FeatureException.badRequest("metric_code 不能为空");
        }
        String range = FeatureJson.string(params.get("range"), "instant").trim();
        if (range.isEmpty()) {
            range = "instant";
        }
        if (!List.of("instant", "1h", "6h", "24h").contains(range)) {
            throw new FeatureException(400, "validation_error", "range 仅支持 instant / 1h / 6h / 24h");
        }

        Map<String, Object> profileRow = !podUid.isEmpty() ? repo.profileRowByPodUid(podUid) : null;
        if (profileRow == null && !podName.isEmpty()) {
            profileRow = repo.profileRowByNamespaceAndPodName(ns, podName);
        }
        if (profileRow != null) {
            if (podName.isEmpty()) {
                podName = FeatureJson.string(profileRow.get("pod_name"), "");
            }
            if (podUid.isEmpty()) {
                podUid = FeatureJson.string(profileRow.get("pod_uid"), "");
            }
        }
        if (podName.isEmpty()) {
            throw new FeatureException(400, "validation_error", "pod_name 不能为空");
        }

        Map<String, Object> metricDef = null;
        Map<String, Object> binding = repo.latestBindingByPod(podUid, ns, podName);
        if (binding != null) {
            Map<String, Object> tRow = repo.templateRowById(FeatureJson.longValue(binding.get("strategy_template_id"), 0L));
            metricDef = findDefinition(tRow, code);
        }

        String appType = profileRow != null ? FeatureJson.string(profileRow.get("app_type"), "") : "";
        if (metricDef == null) {
            String key = defaultTemplateKeyForAppType(appType);
            metricDef = findDefinition(repo.latestPublishedByKey(key), code);
        }
        if (metricDef == null && binding != null) {
            metricDef = findDefinition(repo.latestPublishedByKey(FeatureJson.string(binding.get("strategy_template_key"), "")), code);
        }
        if (metricDef == null) {
            for (Map<String, Object> tRow : repo.queryTemplateRows(null, "PUBLISHED")) {
                metricDef = findDefinition(tRow, code);
                if (metricDef != null) {
                    break;
                }
            }
        }
        if (metricDef == null) {
            throw new FeatureException(400, "metric_not_found", "指标定义不存在: " + code);
        }

        String selector = "namespace=" + FeatureJson.promQuote(ns) + ",pod=" + FeatureJson.promQuote(podName);
        List<String> candidates = new ArrayList<>();
        String primary = FeatureJson.string(metricDef.get("promql_template"), "").trim();
        if (!primary.isEmpty()) {
            candidates.add(primary);
        }
        for (String fb : FeatureJson.stringList(metricDef.get("fallback_promql_templates"))) {
            if (fb != null && !fb.isBlank()) {
                candidates.add(fb.trim());
            }
        }

        List<Map<String, Object>> series = List.of();
        List<String> errors = new ArrayList<>();
        for (String tpl : candidates) {
            String promql = renderPromql(tpl, selector);
            try {
                List<JsonNode> raw = executeQuery(promql, range);
                List<Map<String, Object>> parsed = parseSeries(raw, ns, podName, code);
                if (!parsed.isEmpty()) {
                    series = parsed;
                    break;
                }
            } catch (PrometheusUnavailableException e) {
                log.warn("prometheus query unavailable, promql={}, cause={}", promql, msg(e), e.getCause());
                throw new FeatureException(503, "prometheus_unavailable", "Prometheus 暂不可用: " + msg(e));
            } catch (FeatureException e) {
                throw e;
            } catch (RuntimeException e) {
                log.warn("pod metric query failed for promql {}: {}", promql, e.getMessage());
                errors.add(msg(e));
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pod_uid", podUid);
        out.put("namespace", ns);
        out.put("pod_name", podName);
        out.put("app_type", appType.isEmpty() ? "UNKNOWN" : appType);
        out.put("metric_code", code);
        out.put("title", FeatureJson.string(metricDef.get("title"), code));
        out.put("unit", FeatureJson.string(metricDef.get("unit"), "count"));
        out.put("range", range);
        out.put("series", series);
        if (series.isEmpty() && !errors.isEmpty()) {
            out.put("warning", "部分查询表达式执行失败: " + String.join("; ", errors));
        }
        return out;
    }

    private List<JsonNode> executeQuery(String promql, String range) {
        if ("instant".equals(range)) {
            return prometheusClient.query(promql);
        }
        OffsetDateTime end = OffsetDateTime.now(ZoneOffset.UTC);
        long seconds;
        long step;
        switch (range) {
            case "1h" -> {
                seconds = 3600;
                step = 30;
            }
            case "6h" -> {
                seconds = 21600;
                step = 120;
            }
            default -> {
                seconds = 86400;
                step = 300;
            }
        }
        return prometheusClient.queryRange(promql, end.minusSeconds(seconds), end, step);
    }

    static String renderPromql(String template, String selector) {
        String inner = selector == null ? "" : selector;
        String q = template.replace("{selector}", inner.isEmpty() ? "{}" : "{" + inner + "}")
                .replace("{selector,", "{" + inner + ",")
                .replace(",selector}", "," + inner + "}");
        q = q.replace("{,", "{").replace(",,", ",").replace(",}", "}").replace("{}", "");
        return q;
    }

    private Map<String, Object> findDefinition(Map<String, Object> templateRow, String code) {
        if (templateRow == null) {
            return null;
        }
        Map<String, Object> map = templateRow.containsKey("metric_definitions") && !(templateRow.get("metric_definitions") instanceof String)
                ? templateRow : repo.toTemplateMap(templateRow);
        for (Object o : FeatureJson.asList(map.get("metric_definitions"))) {
            Map<String, Object> d = FeatureJson.asMap(o);
            if (code.equals(FeatureJson.string(d.get("code"), ""))) {
                return d;
            }
        }
        return null;
    }

    private static String defaultTemplateKeyForAppType(String appType) {
        String a = appType == null ? "" : appType.toUpperCase(java.util.Locale.ROOT);
        return switch (a) {
            case "JAVA", "SPRING", "TOMCAT" -> "jvm-standard";
            case "TONGWEB" -> "tongweb-standard";
            case "THS" -> "ths-standard";
            default -> "http-generic";
        };
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseSeries(List<JsonNode> raw, String ns, String podName, String code) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        for (JsonNode item : raw) {
            if (item == null) {
                continue;
            }
            Map<String, Object> labels = item.get("metric") != null
                    ? FeatureJson.MAPPER.convertValue(item.get("metric"), Map.class) : new LinkedHashMap<>();
            String labelPod = FeatureJson.string(labels.get("pod"), "");
            if (labelPod.isEmpty()) {
                labelPod = FeatureJson.string(labels.get("exported_pod"), "");
            }
            if (!labelPod.isEmpty() && !podName.equals(labelPod)) {
                continue;
            }
            String labelNs = FeatureJson.string(labels.get("namespace"), "");
            if (!labelNs.isEmpty() && !ns.equals(labelNs)) {
                continue;
            }

            List<Map<String, Object>> samples = new ArrayList<>();
            JsonNode value = item.get("value");
            if (value != null && value.isArray() && value.size() == 2) {
                addSample(samples, value.get(0), value.get(1));
            }
            JsonNode values = item.get("values");
            if (values != null && values.isArray()) {
                for (JsonNode pt : values) {
                    if (pt != null && pt.isArray() && pt.size() == 2) {
                        addSample(samples, pt.get(0), pt.get(1));
                    }
                }
            }
            if (samples.isEmpty()) {
                continue;
            }
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("name", FeatureJson.string(labels.get("__name__"), code));
            s.put("labels", labels);
            s.put("samples", samples);
            out.add(s);
        }
        return out;
    }

    private static void addSample(List<Map<String, Object>> samples, JsonNode tsNode, JsonNode valNode) {
        double tsSec = tsNode.asDouble(Double.NaN);
        double val = valNode.asDouble(Double.NaN);
        if (Double.isNaN(tsSec) || Double.isInfinite(tsSec) || Double.isNaN(val) || Double.isInfinite(val)) {
            return;
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("timestamp", FeatureJson.iso((long) (tsSec * 1000)));
        p.put("value", val);
        samples.add(p);
    }

    private static String msg(Throwable e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
