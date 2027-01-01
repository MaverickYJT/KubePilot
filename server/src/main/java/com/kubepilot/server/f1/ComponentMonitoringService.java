package com.kubepilot.server.f1;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.kubepilot.server.client.CollectorClient;
import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.integration.PrometheusClient;
import com.kubepilot.server.observability.FeatureJson;
import com.kubepilot.server.observability.ObservabilityProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class ComponentMonitoringService {
    private static final String COMPONENT_TARGETS_PATH = "/internal/v1/observability/component-targets";

    private final CollectorClient collectorClient;
    private final PrometheusClient prometheusClient;
    private final MappingService mappingService;
    private final MetricCodeCatalog catalog;
    private final JdbcTemplate jdbc;
    private final ObservabilityProperties properties;

    public ComponentMonitoringService(CollectorClient collectorClient, PrometheusClient prometheusClient,
                                      MappingService mappingService, MetricCodeCatalog catalog,
                                      JdbcTemplate jdbc, ObservabilityProperties properties) {
        this.collectorClient = collectorClient;
        this.prometheusClient = prometheusClient;
        this.mappingService = mappingService;
        this.catalog = catalog;
        this.jdbc = jdbc;
        this.properties = properties;
    }

    public Map<String, Object> components() {
        List<Map<String, Object>> goItems = new ArrayList<>();
        String goError = null;
        try {
            JsonNode resp = collectorClient.get(COMPONENT_TARGETS_PATH);
            JsonNode items = resp == null ? null : resp.get("items");
            if (items != null && items.isArray()) {
                for (JsonNode node : items) {
                    goItems.add(FeatureJson.asMap(node));
                }
            }
        } catch (Exception ex) {
            goError = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        }

        List<JsonNode> targets = new ArrayList<>();
        String promError = null;
        try {
            JsonNode data = prometheusClient.getData("/api/v1/targets", Map.of("state", "active"));
            JsonNode active = data == null ? null : data.get("activeTargets");
            if (active != null && active.isArray()) {
                active.forEach(targets::add);
            }
        } catch (Exception ex) {
            promError = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        }

        List<Map<String, Object>> items = new ArrayList<>();
        int healthyCount = 0;
        int totalInstances = 0;
        for (String component : ComponentTypes.ALL) {
            List<Map<String, Object>> compInstances = new ArrayList<>();
            for (Map<String, Object> gi : goItems) {
                String ic = ComponentTypes.normalize(FeatureJson.string(gi.get("component_type"), ""));
                if (component.equals(ic)) {
                    compInstances.add(gi);
                }
            }
            int instanceCount = compInstances.size();
            int readyCount = 0;
            int loopbackCount = 0;
            boolean anyTcpUnreachable = false;
            List<String> instanceAddrs = new ArrayList<>();
            for (Map<String, Object> gi : compInstances) {
                if (FeatureJson.bool(gi.get("ready"), false)) {
                    readyCount++;
                }
                if (FeatureJson.bool(gi.get("loopback_bound"), false)) {
                    loopbackCount++;
                }
                if (!FeatureJson.bool(gi.get("tcp_reachable"), true)) {
                    anyTcpUnreachable = true;
                }
                String inst = FeatureJson.string(gi.get("instance"), "");
                if (!inst.isEmpty()) {
                    instanceAddrs.add(inst);
                }
            }
            int targetTotal = 0;
            int targetUp = 0;
            for (JsonNode t : targets) {
                if (matchesComponentTarget(t, component, instanceAddrs)) {
                    targetTotal++;
                    if ("up".equalsIgnoreCase(t.path("health").asText(""))) {
                        targetUp++;
                    }
                }
            }

            String healthStatus;
            StringBuilder desc = new StringBuilder(ComponentTypes.description(component));
            if (goError != null) {
                healthStatus = "unknown";
                desc.append("；Collector 不可用，组件实例状态未知");
            } else if (instanceCount == 0) {
                healthStatus = "down";
                desc.append("；未发现运行实例");
            } else if (targetUp > 0) {
                if (readyCount == instanceCount && targetUp >= targetTotal && targetUp >= instanceCount) {
                    healthStatus = "healthy";
                } else {
                    healthStatus = "degraded";
                    desc.append("；部分实例或采集目标未就绪");
                }
            } else if (loopbackCount > 0) {
                healthStatus = "degraded";
                desc.append("；组件绑定 loopback 地址（").append(loopbackCount).append(" 个实例 loopback_bound），Prometheus 无法直接抓取到 up 目标");
            } else if (anyTcpUnreachable) {
                healthStatus = "down";
                desc.append("；实例 TCP 端口不可达且无 up 采集目标");
            } else if (promError != null) {
                healthStatus = "unknown";
                desc.append("；Prometheus 不可用，无法确认抓取状态");
            } else {
                healthStatus = readyCount > 0 ? "degraded" : "down";
                desc.append("；实例已发现但无 up 的 Prometheus target");
            }
            if ("healthy".equals(healthStatus)) {
                healthyCount++;
            }
            totalInstances += instanceCount;

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("component_type", component);
            item.put("name", ComponentTypes.displayName(component));
            item.put("description", desc.toString());
            item.put("instance_count", instanceCount);
            item.put("ready_count", readyCount);
            item.put("target_up_count", targetUp);
            item.put("target_total_count", targetTotal);
            item.put("health_status", healthStatus);
            item.put("loopback_count", loopbackCount);
            item.put("metrics_available", targetUp > 0);
            if (goError != null) {
                item.put("error", goError);
            }
            if (promError != null) {
                item.put("prometheus_error", promError);
            }
            items.add(item);
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("component_count", items.size());
        summary.put("healthy_count", healthyCount);
        summary.put("instance_count", totalInstances);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("summary", summary);
        if (goError != null) {
            out.put("error", goError);
        }
        return out;
    }

    public Map<String, Object> instances(String componentTypeRaw) {
        String componentType = ComponentTypes.require(componentTypeRaw);
        List<Map<String, Object>> goItems = new ArrayList<>();
        String goError = null;
        try {
            JsonNode resp = collectorClient.get(COMPONENT_TARGETS_PATH);
            JsonNode items = resp == null ? null : resp.get("items");
            if (items != null && items.isArray()) {
                for (JsonNode node : items) {
                    Map<String, Object> m = FeatureJson.asMap(node);
                    String ic = ComponentTypes.normalize(FeatureJson.string(m.get("component_type"), ""));
                    if (componentType.equals(ic)) {
                        goItems.add(m);
                    }
                }
            }
        } catch (Exception ex) {
            goError = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        }

        List<JsonNode> targets = new ArrayList<>();
        String promError = null;
        try {
            JsonNode data = prometheusClient.getData("/api/v1/targets", Map.of("state", "active"));
            JsonNode active = data == null ? null : data.get("activeTargets");
            if (active != null && active.isArray()) {
                active.forEach(targets::add);
            }
        } catch (Exception ex) {
            promError = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        }

        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> gi : goItems) {
            Map<String, Object> out = new LinkedHashMap<>(gi);
            String instance = FeatureJson.string(gi.get("instance"), "");
            JsonNode matched = findTargetForInstance(targets, instance);
            Boolean up = null;
            String health = "unknown";
            Map<String, Object> mergedLabels = new LinkedHashMap<>();
            if (matched != null) {
                JsonNode tl = matched.get("labels");
                if (tl != null && tl.isObject()) {
                    tl.fields().forEachRemaining(e -> mergedLabels.put(e.getKey(), e.getValue().asText()));
                }
                String th = matched.path("health").asText("");
                if ("up".equalsIgnoreCase(th)) {
                    up = true;
                    health = "up";
                } else if (!th.isEmpty()) {
                    up = false;
                    health = "down";
                }
            }
            mergedLabels.putAll(FeatureJson.asMap(gi.get("labels")));
            out.put("labels", mergedLabels);
            out.put("up", up);
            out.put("health", health);
            items.add(out);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        if (goError != null) {
            result.put("error", goError);
        }
        if (promError != null) {
            result.put("prometheus_error", promError);
        }
        return result;
    }

    public Map<String, Object> prometheusStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            JsonNode data = prometheusClient.getData("/api/v1/targets", Map.of("state", "active"));
            JsonNode active = data == null ? null : data.get("activeTargets");
            List<JsonNode> targets = new ArrayList<>();
            if (active != null && active.isArray()) {
                active.forEach(targets::add);
            }
            int up = 0;
            int compTotal = 0;
            int compUp = 0;
            for (JsonNode t : targets) {
                boolean isUp = "up".equalsIgnoreCase(t.path("health").asText(""));
                if (isUp) {
                    up++;
                }
                if (matchesAnyComponent(t)) {
                    compTotal++;
                    if (isUp) {
                        compUp++;
                    }
                }
            }
            out.put("reachable", true);
            out.put("targets_total", targets.size());
            out.put("targets_up", up);
            out.put("targets_down", targets.size() - up);
            out.put("component_targets_up", compUp);
            out.put("component_targets_total", compTotal);
            out.put("timestamp", FeatureJson.iso(System.currentTimeMillis()));
        } catch (Exception ex) {
            out.put("reachable", false);
            out.put("targets_total", 0);
            out.put("targets_up", 0);
            out.put("targets_down", 0);
            out.put("component_targets_up", 0);
            out.put("component_targets_total", 0);
            out.put("timestamp", FeatureJson.iso(System.currentTimeMillis()));
            out.put("error", ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
        }
        return out;
    }

    public Map<String, Object> queryMetrics(Map<String, String> params) {
        String code = params.get("metric_code") == null ? "" : params.get("metric_code").trim();
        if (code.isEmpty() || !catalog.contains(code)) {
            throw FeatureException.badRequest("metric_code is required and must exist in metric-codes catalog");
        }
        String compRaw = params.get("component_type");
        String componentType = compRaw == null || compRaw.isBlank() ? null : ComponentTypes.normalize(compRaw);
        if (compRaw != null && !compRaw.isBlank() && componentType == null) {
            throw FeatureException.badRequest("Invalid component_type: " + compRaw);
        }

        Map<String, Object> mapping = findPublishedForQuery(code, componentType);
        if (mapping == null) {
            throw FeatureException.badRequest("No PUBLISHED mapping found for metric_code=" + code
                    + (componentType == null ? "" : ", component_type=" + componentType));
        }

        String instance = cleanFilter(params.get("instance"));
        String namespace = cleanFilter(params.get("namespace"));
        String pod = cleanFilter(params.get("pod"));

        Map<String, String> selectorMatchers = new LinkedHashMap<>();
        if (instance != null) {
            selectorMatchers.put("instance", instance);
        }
        String templateRaw = FeatureJson.string(mapping.get("promql_template"), "");
        String promql;
        if (templateRaw.contains("{selector}")) {
            promql = mappingService.effectivePromql(mapping, selectorMatchers);
        } else {
            promql = mappingService.effectivePromql(mapping, Map.of());
        }

        String rangeParam = params.get("range") == null ? "" : params.get("range").trim();
        Long startMs = FeatureJson.epochMillis(params.get("start"));
        Long endMs = FeatureJson.epochMillis(params.get("end"));
        boolean explicitInstant = "true".equalsIgnoreCase(String.valueOf(params.get("instant")).trim());
        boolean instant = explicitInstant || "instant".equalsIgnoreCase(rangeParam)
                || (rangeParam.isEmpty() && startMs == null && endMs == null);

        List<Map<String, Object>> seriesOut = new ArrayList<>();
        if (instant) {
            List<JsonNode> results = prometheusClient.query(promql);
            for (JsonNode item : results) {
                Map<String, Object> rawLabels = FeatureJson.asMap(item.get("metric"));
                if (!labelFiltersMatch(rawLabels, instance, namespace, pod)) {
                    continue;
                }
                List<Map<String, Object>> samples = new ArrayList<>();
                JsonNode v = item.get("value");
                if (v != null && v.isArray() && v.size() == 2) {
                    Double val = transformValue(mapping, v.get(1).asText());
                    if (val != null) {
                        Map<String, Object> s = new LinkedHashMap<>();
                        s.put("timestamp", FeatureJson.iso((long) (v.get(0).asDouble() * 1000)));
                        s.put("value", val);
                        samples.add(s);
                    }
                }
                Map<String, Object> series = new LinkedHashMap<>();
                series.put("labels", mappingService.transformLabels(mapping, rawLabels));
                series.put("samples", samples);
                seriesOut.add(series);
            }
        } else {
            long nowMs = System.currentTimeMillis();
            long effectiveEnd = endMs != null ? endMs : nowMs;
            long effectiveStart;
            if (startMs != null && endMs != null) {
                effectiveStart = startMs;
            } else if (startMs != null) {
                effectiveStart = startMs;
            } else {
                long windowSeconds = parseRangeSeconds(rangeParam.isEmpty() ? "1h" : rangeParam);
                if (windowSeconds > 7 * 86400L) {
                    throw FeatureException.badRequest("Query time window must not exceed 7 days");
                }
                effectiveStart = effectiveEnd - windowSeconds * 1000L;
            }
            long windowSeconds = (effectiveEnd - effectiveStart) / 1000L;
            if (windowSeconds <= 0) {
                throw FeatureException.badRequest("end must be greater than start");
            }
            if (windowSeconds > 7 * 86400L) {
                throw FeatureException.badRequest("Query time window must not exceed 7 days");
            }
            long step;
            if (params.get("step") != null && !String.valueOf(params.get("step")).isBlank()) {
                try {
                    step = Long.parseLong(String.valueOf(params.get("step")).trim());
                } catch (NumberFormatException ex) {
                    throw FeatureException.badRequest("Invalid step: " + params.get("step"));
                }
                if (step < 15 || step > 3600) {
                    throw FeatureException.badRequest("step must be between 15 and 3600 seconds");
                }
            } else {
                step = Math.max(15, Math.min(3600, (long) Math.ceil(windowSeconds / 500.0)));
            }
            if (windowSeconds / step > 2000) {
                step = Math.max(step, (long) Math.ceil(windowSeconds / 2000.0));
            }
            if (windowSeconds / step > 2000 || step > 3600) {
                throw FeatureException.badRequest("Query step points exceed 2000 limit; use a larger step");
            }

            OffsetDateTime startOdt = OffsetDateTime.ofInstant(Instant.ofEpochMilli(effectiveStart), ZoneOffset.UTC);
            OffsetDateTime endOdt = OffsetDateTime.ofInstant(Instant.ofEpochMilli(effectiveEnd), ZoneOffset.UTC);
            List<JsonNode> results = prometheusClient.queryRange(promql, startOdt, endOdt, step);
            for (JsonNode item : results) {
                Map<String, Object> rawLabels = FeatureJson.asMap(item.get("metric"));
                if (!labelFiltersMatch(rawLabels, instance, namespace, pod)) {
                    continue;
                }
                List<Map<String, Object>> samples = new ArrayList<>();
                JsonNode values = item.get("values");
                if (values != null && values.isArray()) {
                    for (JsonNode point : values) {
                        if (point != null && point.isArray() && point.size() == 2) {
                            Double val = transformValue(mapping, point.get(1).asText());
                            if (val != null) {
                                Map<String, Object> s = new LinkedHashMap<>();
                                s.put("timestamp", FeatureJson.iso((long) (point.get(0).asDouble() * 1000)));
                                s.put("value", val);
                                samples.add(s);
                            }
                        }
                    }
                }
                Map<String, Object> series = new LinkedHashMap<>();
                series.put("labels", mappingService.transformLabels(mapping, rawLabels));
                series.put("samples", samples);
                seriesOut.add(series);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("metric_code", code);
        out.put("title", catalog.nameOf(code, code));
        out.put("unit", FeatureJson.string(mapping.get("unit"), catalog.unitOf(code, "count")));
        out.put("series", seriesOut);
        return out;
    }

    private Map<String, Object> findPublishedForQuery(String code, String componentType) {
        List<Long> ids;
        if (componentType != null && !"*".equals(componentType)) {
            ids = jdbc.query("SELECT id FROM metric_mappings WHERE target_metric_code=? AND status='PUBLISHED' "
                            + "AND component_type IN (?, '*') "
                            + "ORDER BY priority ASC, CASE WHEN component_type=? THEN 0 ELSE 1 END, version DESC, id DESC LIMIT 1",
                    (rs, rn) -> rs.getLong(1), code, componentType, componentType);
        } else {
            ids = jdbc.query("SELECT id FROM metric_mappings WHERE target_metric_code=? AND status='PUBLISHED' "
                            + "ORDER BY priority ASC, version DESC, id DESC LIMIT 1",
                    (rs, rn) -> rs.getLong(1), code);
        }
        if (ids.isEmpty()) {
            return null;
        }
        return mappingService.toView(mappingService.getRow(ids.get(0)));
    }

    private Double transformValue(Map<String, Object> mapping, String rawVal) {
        try {
            double raw = Double.parseDouble(rawVal);
            double mult = mapping.get("value_multiplier") instanceof Number n ? n.doubleValue() : 1.0;
            double offset = mapping.get("value_offset") instanceof Number n ? n.doubleValue() : 0.0;
            return raw * mult + offset;
        } catch (Exception ex) {
            return null;
        }
    }

    private boolean labelFiltersMatch(Map<String, Object> labels, String instance, String namespace, String pod) {
        if (instance != null && labels.containsKey("instance")
                && !instance.equals(String.valueOf(labels.get("instance")))) {
            return false;
        }
        if (namespace != null && labels.containsKey("namespace")
                && !namespace.equals(String.valueOf(labels.get("namespace")))) {
            return false;
        }
        if (pod != null) {
            if (labels.containsKey("pod") && !pod.equals(String.valueOf(labels.get("pod")))) {
                return false;
            }
            if (!labels.containsKey("pod") && labels.containsKey("exported_pod")
                    && !pod.equals(String.valueOf(labels.get("exported_pod")))) {
                return false;
            }
        }
        return true;
    }

    private long parseRangeSeconds(String range) {
        if (range.matches("\\d+")) {
            return Long.parseLong(range);
        }
        if (range.matches("\\d+[smhd]")) {
            long n = Long.parseLong(range.substring(0, range.length() - 1));
            char unit = range.charAt(range.length() - 1);
            return switch (unit) {
                case 's' -> n;
                case 'm' -> n * 60;
                case 'h' -> n * 3600;
                case 'd' -> n * 86400;
                default -> n;
            };
        }
        throw FeatureException.badRequest("Unsupported range: " + range + " (expected e.g. 1h, 6h, 24h, instant)");
    }

    private String cleanFilter(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.length() > 512 || trimmed.contains("\n") || trimmed.contains("\r")) {
            throw FeatureException.badRequest("Invalid filter value length or characters");
        }
        return trimmed;
    }

    private boolean matchesComponentTarget(JsonNode target, String component, List<String> instanceAddrs) {
        JsonNode labels = target.get("labels");
        JsonNode disc = target.get("discoveredLabels");
        String labelComp = text(labels, "kubepilot_io_component_type");
        if (labelComp.isEmpty()) {
            labelComp = text(labels, "kubepilot.io/component-type");
        }
        if (component.equals(labelComp)) {
            return true;
        }
        String discComp = text(disc, "__meta_kubernetes_service_label_kubepilot_io_component_type");
        if (component.equals(discComp)) {
            return true;
        }
        String inst = text(labels, "instance");
        if (inst.isEmpty()) {
            inst = text(disc, "__address__");
        }
        if (!inst.isEmpty() && instanceAddrs.contains(inst)) {
            return true;
        }
        String job = text(labels, "job").toLowerCase(Locale.ROOT);
        if (job.isEmpty()) {
            job = text(labels, "job_name").toLowerCase(Locale.ROOT);
        }
        return switch (component) {
            case ComponentTypes.APISERVER -> job.contains("apiserver") && !job.contains("kubelet");
            case ComponentTypes.ETCD -> job.contains("etcd");
            case ComponentTypes.SCHEDULER -> job.contains("scheduler");
            case ComponentTypes.CONTROLLER_MANAGER -> job.contains("controller-manager")
                    || job.contains("controller_manager") || job.contains("controllermanager");
            case ComponentTypes.COREDNS -> job.contains("coredns") || job.contains("kube-dns");
            default -> false;
        };
    }

    private boolean matchesAnyComponent(JsonNode target) {
        for (String c : ComponentTypes.ALL) {
            if (matchesComponentTarget(target, c, List.of())) {
                return true;
            }
        }
        return false;
    }

    private JsonNode findTargetForInstance(List<JsonNode> targets, String instance) {
        if (instance == null || instance.isEmpty()) {
            return null;
        }
        String hostOnly = instance.contains(":") ? instance.substring(0, instance.indexOf(':')) : instance;
        JsonNode fallback = null;
        for (JsonNode t : targets) {
            JsonNode labels = t.get("labels");
            JsonNode disc = t.get("discoveredLabels");
            String instLabel = text(labels, "instance");
            String address = text(disc, "__address__");
            if (instance.equals(instLabel) || instance.equals(address)) {
                return t;
            }
            String resolved = text(labels, "__address__");
            if (instance.equals(resolved)) {
                fallback = t;
            }
            if (fallback == null && hostOnly.length() > 3 && !hostOnly.contains(":") && !hostOnly.matches(".*\\d+\\.\\d+.*")) {
                if (instLabel.startsWith(hostOnly + ":")) {
                    fallback = t;
                }
            }
        }
        return fallback;
    }

    private String text(JsonNode node, String field) {
        return node != null && node.get(field) != null ? node.get(field).asText("") : "";
    }
}
