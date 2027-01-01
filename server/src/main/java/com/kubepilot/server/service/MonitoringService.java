package com.kubepilot.server.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;

import com.fasterxml.jackson.databind.JsonNode;
import com.kubepilot.server.client.CollectorClient;
import com.kubepilot.server.error.HttpErrorException;
import com.kubepilot.server.integration.PrometheusClient;
import com.kubepilot.server.validation.QuantityParser;
import org.springframework.stereotype.Service;

@Service
public class MonitoringService {
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final String RE_SPECIAL_CHARS = "()[]{}?*+-|^$\\.&~# \t\n\r\u000B\f";
    private static final int MAX_SAMPLES = 10000;
    private static final long MAX_RANGE_SECONDS = 7L * 24 * 3600;

    private static final Map<String, MetricSpec> METRICS = new LinkedHashMap<>();

    static {
        METRICS.put("node_cpu", new MetricSpec("cores", MonitoringService::cpuExpr, "node"));
        METRICS.put("node_memory", new MetricSpec("bytes", MonitoringService::memoryExpr, "node"));
        METRICS.put("pod_cpu", new MetricSpec("cores", p -> podCpuExpr(p, "pod"), "pod"));
        METRICS.put("pod_memory", new MetricSpec("bytes", p -> podMemoryExpr(p, "pod"), "pod"));
        METRICS.put("deployment_cpu", new MetricSpec("cores", p -> podCpuExpr(p, "pod"), "deployment"));
        METRICS.put("deployment_memory", new MetricSpec("bytes", p -> podMemoryExpr(p, "pod"), "deployment"));
    }

    private final CollectorClient collectorClient;
    private final PrometheusClient prometheusClient;

    public MonitoringService(CollectorClient collectorClient, PrometheusClient prometheusClient) {
        this.collectorClient = collectorClient;
        this.prometheusClient = prometheusClient;
    }

    public Map<String, Object> clusterOverview() {
        JsonNode overview = collectorClient.get("/internal/v1/cluster/overview-snapshot");
        List<JsonNode> nodes = asList(overview == null ? null : overview.get("nodes"));
        int readyNodeCount = 0;
        for (JsonNode node : nodes) {
            if (node.path("ready").asBoolean(false)) {
                readyNodeCount++;
            }
        }

        VectorSum cpuUsage = sumVector(prometheusClient.query(
                "sum(rate(container_cpu_usage_seconds_total{container!=\"\",container!=\"POD\",image!=\"\"}[5m]))"));
        VectorSum memoryUsage = sumVector(prometheusClient.query(
                "sum(container_memory_working_set_bytes{container!=\"\",container!=\"POD\",image!=\"\"})"));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("node_count", nodes.size());
        result.put("ready_node_count", readyNodeCount);
        result.put("cpu_capacity", mv(quantitySum(nodes, "capacity", "cpu"), "cores", null));
        result.put("cpu_allocatable", mv(quantitySum(nodes, "allocatable", "cpu"), "cores", null));
        result.put("cpu_usage", mv(cpuUsage.value(), "cores", cpuUsage.timestamp()));
        result.put("memory_capacity", mv(quantitySum(nodes, "capacity", "memory"), "bytes", null));
        result.put("memory_allocatable", mv(quantitySum(nodes, "allocatable", "memory"), "bytes", null));
        result.put("memory_usage", mv(memoryUsage.value(), "bytes", memoryUsage.timestamp()));
        result.put("pod_count", overview == null ? 0 : overview.path("pod_count").asInt(0));
        result.put("running_pod_count", overview == null ? 0 : overview.path("running_pod_count").asInt(0));
        result.put("pending_pod_count", overview == null ? 0 : overview.path("pending_pod_count").asInt(0));
        return result;
    }

    public Map<String, Object> nodeMonitoring(String nodeName) {
        JsonNode node = collectorClient.get("/internal/v1/nodes/" + encodePath(nodeName) + "/snapshot");
        String matcher = selector("node", nodeName);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        OffsetDateTime start = now.minusHours(1);

        VectorSum cpu = sumVector(prometheusClient.query(cpuExpr(matcher)));
        VectorSum memory = sumVector(prometheusClient.query(memoryExpr(matcher)));
        List<Map<String, Object>> cpuHistory = parseMatrix(prometheusClient.queryRange(cpuExpr(matcher), start, now, 30));
        List<Map<String, Object>> memoryHistory = parseMatrix(prometheusClient.queryRange(memoryExpr(matcher), start, now, 30));

        List<JsonNode> singleNode = List.of(node);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("node_name", nodeName);
        result.put("cpu_usage", mv(cpu.value(), "cores", cpu.timestamp()));
        result.put("cpu_capacity", mv(quantitySum(singleNode, "capacity", "cpu"), "cores", null));
        result.put("cpu_allocatable", mv(quantitySum(singleNode, "allocatable", "cpu"), "cores", null));
        result.put("memory_usage", mv(memory.value(), "bytes", memory.timestamp()));
        result.put("memory_capacity", mv(quantitySum(singleNode, "capacity", "memory"), "bytes", null));
        result.put("memory_allocatable", mv(quantitySum(singleNode, "allocatable", "memory"), "bytes", null));
        result.put("cpu_history", cpuHistory);
        result.put("memory_history", memoryHistory);
        return result;
    }

    public Map<String, Object> podMonitoring(String namespace, String podName) {
        JsonNode pod = collectorClient.get("/internal/v1/pods/" + encodePath(namespace) + "/" + encodePath(podName) + "/snapshot");
        String matcher = selector("namespace", namespace, "pod", podName);
        String phase = pod != null && pod.hasNonNull("phase") ? pod.get("phase").asText() : null;
        boolean terminated = "Succeeded".equals(phase) || "Failed".equals(phase);

        Map<String, Point> cpuMap = new LinkedHashMap<>();
        Map<String, Point> memoryMap = new LinkedHashMap<>();
        if (!terminated) {
            cpuMap = promPointsByContainer(prometheusClient.query(podCpuExpr(matcher)));
            memoryMap = promPointsByContainer(prometheusClient.query(podMemoryExpr(matcher)));
        }

        List<JsonNode> specContainers = new ArrayList<>(asList(pod == null ? null : pod.get("containers")));
        specContainers.sort(Comparator.comparing(c -> c.path("name").asText("")));

        List<Map<String, Object>> containers = new ArrayList<>();
        List<OffsetDateTime> sampleTimes = new ArrayList<>();
        for (JsonNode container : specContainers) {
            String name = container.path("name").asText("");
            Point cpuValue = cpuMap.get(name);
            Point memoryValue = memoryMap.get(name);
            if (cpuValue != null) {
                sampleTimes.add(cpuValue.timestamp());
            }
            if (memoryValue != null) {
                sampleTimes.add(memoryValue.timestamp());
            }
            Map<String, String> requests = toStringMap(container.get("requests"));
            Map<String, String> limits = toStringMap(container.get("limits"));

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("container_name", name);
            item.put("cpu_usage", mv(cpuValue != null ? cpuValue.value() : null, "cores",
                    cpuValue != null ? cpuValue.timestamp() : null));
            item.put("memory_usage", mv(memoryValue != null ? memoryValue.value() : null, "bytes",
                    memoryValue != null ? memoryValue.timestamp() : null));
            item.put("cpu_requests", QuantityParser.toDouble(requests, "cpu"));
            item.put("cpu_limits", QuantityParser.toDouble(limits, "cpu"));
            item.put("memory_requests", QuantityParser.toDouble(requests, "memory"));
            item.put("memory_limits", QuantityParser.toDouble(limits, "memory"));
            containers.add(item);
        }

        OffsetDateTime maxSampleTime = sampleTimes.stream().max(Comparator.naturalOrder()).orElse(null);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("namespace", namespace);
        result.put("pod_name", podName);
        result.put("phase", phase);
        result.put("terminated", terminated);
        result.put("cpu_usage", mv(cpuMap.isEmpty() ? null : sumValues(cpuMap), "cores", maxSampleTime));
        result.put("memory_usage", mv(memoryMap.isEmpty() ? null : sumValues(memoryMap), "bytes", maxSampleTime));
        result.put("containers", containers);
        result.put("restart_count", pod == null ? 0 : pod.path("restart_count").asInt(0));
        result.put("sample_time", maxSampleTime);
        return result;
    }

    public Map<String, Object> deploymentMonitoring(String namespace, String deploymentName) {
        JsonNode snapshot = deploymentTrackingSnapshot(namespace, deploymentName);
        List<JsonNode> ownedPods = extractOwnedPods(snapshot);
        List<String> podNames = sortedPodNames(ownedPods);

        Map<String, Point> cpuMap = new LinkedHashMap<>();
        Map<String, Point> memoryMap = new LinkedHashMap<>();
        String matcher = null;
        if (!podNames.isEmpty()) {
            matcher = podMatcher(namespace, podNames);
            cpuMap = promPointsByPod(prometheusClient.query(podCpuExpr(matcher, "pod")));
            memoryMap = promPointsByPod(prometheusClient.query(podMemoryExpr(matcher, "pod")));
        }

        List<Map<String, Object>> podUsage = new ArrayList<>();
        for (JsonNode pod : ownedPods) {
            String name = pod.path("name").asText("");
            String phase = pod.hasNonNull("phase") ? pod.get("phase").asText() : null;
            if (phase == null || phase.isEmpty()) {
                phase = "Unknown";
            }
            Point cpuPoint = cpuMap.get(name);
            Point memoryPoint = memoryMap.get(name);

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("pod_name", name);
            item.put("phase", phase);
            item.put("cpu_usage", cpuPoint != null ? mv(cpuPoint.value(), "cores", cpuPoint.timestamp()) : mv(null, "cores", null));
            item.put("memory_usage", memoryPoint != null ? mv(memoryPoint.value(), "bytes", memoryPoint.timestamp()) : mv(null, "bytes", null));
            podUsage.add(item);
        }

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        OffsetDateTime start = now.minusHours(1);
        List<Map<String, Object>> cpuHistory = new ArrayList<>();
        List<Map<String, Object>> memoryHistory = new ArrayList<>();
        if (!podNames.isEmpty()) {
            cpuHistory = parseMatrix(prometheusClient.queryRange(podCpuExpr(matcher, "pod"), start, now, 30));
            memoryHistory = parseMatrix(prometheusClient.queryRange(podMemoryExpr(matcher, "pod"), start, now, 30));
        }

        JsonNode deployment = snapshot == null ? null : snapshot.get("deployment");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("namespace", namespace);
        result.put("deployment_name", deploymentName);
        result.put("desired_replicas", deployment == null ? 0
                : deployment.path("desired_replicas").asInt(deployment.path("replicas").asInt(0)));
        result.put("current_replicas", deployment == null ? 0 : deployment.path("current_replicas").asInt(0));
        result.put("ready_replicas", deployment == null ? 0 : deployment.path("ready_replicas").asInt(0));
        result.put("available_replicas", deployment == null ? 0 : deployment.path("available_replicas").asInt(0));
        result.put("cpu_usage", mv(cpuMap.isEmpty() ? null : sumValues(cpuMap), "cores", maxTime(cpuMap)));
        result.put("memory_usage", mv(memoryMap.isEmpty() ? null : sumValues(memoryMap), "bytes", maxTime(memoryMap)));
        result.put("pods", podUsage);
        result.put("cpu_history", cpuHistory);
        result.put("memory_history", memoryHistory);
        return result;
    }

    public Map<String, Object> queryHistory(
            String metric,
            OffsetDateTime start,
            OffsetDateTime end,
            long step,
            String namespace,
            String node,
            String pod,
            String deployment) {
        MetricSpec spec = metric == null ? null : METRICS.get(metric);
        if (spec == null) {
            throw new HttpErrorException(422, "Unsupported metric type");
        }
        if (start == null || end == null || !end.toInstant().isAfter(start.toInstant())) {
            throw new HttpErrorException(422, "start and end must be timezone-aware and ordered");
        }
        Duration range = Duration.between(start, end);
        double duration = range.getSeconds() + range.getNano() / 1_000_000_000.0;
        if (end.toInstant().isAfter(Instant.now().plusSeconds(60))) {
            throw new HttpErrorException(422, "end cannot be in the future");
        }
        if (duration > MAX_RANGE_SECONDS || duration < step || Math.floor(duration / step) + 1 > MAX_SAMPLES) {
            throw new HttpErrorException(422, "Time range or sample count exceeds the allowed limit");
        }

        Map<String, String> labels = new LinkedHashMap<>();
        if (isNonEmpty(namespace)) {
            labels.put("namespace", namespace);
        }
        if ("node".equals(spec.target())) {
            if (isNonEmpty(node)) {
                labels.put("node", node);
            }
            if (isNonEmpty(namespace) || isNonEmpty(pod) || isNonEmpty(deployment)) {
                throw new HttpErrorException(422, "This metric only accepts the node filter");
            }
        } else if ("pod".equals(spec.target())) {
            if (!isNonEmpty(namespace) || !isNonEmpty(pod) || isNonEmpty(node) || isNonEmpty(deployment)) {
                throw new HttpErrorException(422, "Pod metrics require namespace and pod only");
            }
            labels.put("namespace", namespace);
            labels.put("pod", pod);
        } else {
            if (!isNonEmpty(namespace) || !isNonEmpty(deployment) || isNonEmpty(node) || isNonEmpty(pod)) {
                throw new HttpErrorException(422, "Deployment metrics require namespace and deployment only");
            }
            labels.put("namespace", namespace);
            JsonNode snapshot = deploymentTrackingSnapshot(namespace, deployment);
            List<String> names = sortedPodNames(extractOwnedPods(snapshot));
            if (names.isEmpty()) {
                throw new HttpErrorException(404, "Deployment has no current owned Pods");
            }
            String matcher = podMatcher(namespace, names);
            List<Map<String, Object>> samples = queryRangeSamples(spec.expression().apply(matcher), start, end, step);
            return historyResult(metric, spec.unit(), start, end, step, samples);
        }

        List<Map<String, Object>> samples = queryRangeSamples(spec.expression().apply(selector(labels)), start, end, step);
        return historyResult(metric, spec.unit(), start, end, step, samples);
    }

    public static String label(String value) {
        return jsonQuote(value);
    }

    public static String jsonQuote(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20 || c >= 0x7f) {
                        sb.append("\\u");
                        for (int shift = 12; shift >= 0; shift -= 4) {
                            sb.append(HEX[(c >> shift) & 0xF]);
                        }
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    public static String selector(Map<String, String> labels) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : labels.entrySet()) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(entry.getKey()).append('=').append(label(entry.getValue()));
        }
        return sb.toString();
    }

    public static String selector(String... keyValuePairs) {
        Map<String, String> labels = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValuePairs.length; i += 2) {
            labels.put(keyValuePairs[i], keyValuePairs[i + 1]);
        }
        return selector(labels);
    }

    private static String withBaseMatchers(String matcher) {
        String base = "container!=\"\",container!=\"POD\",image!=\"\"";
        return matcher == null || matcher.isBlank() ? base : matcher + "," + base;
    }

    static String cpuExpr(String matcher) {
        return "sum by (node) (rate(container_cpu_usage_seconds_total{" + withBaseMatchers(matcher) + "}[5m]))";
    }

    static String memoryExpr(String matcher) {
        return "sum by (node) (container_memory_working_set_bytes{" + withBaseMatchers(matcher) + "})";
    }

    static String podCpuExpr(String matcher) {
        return podCpuExpr(matcher, "pod,container");
    }

    static String podCpuExpr(String matcher, String grouping) {
        return "sum by (" + grouping + ") (rate(container_cpu_usage_seconds_total{" + matcher + ",container!=\"\",container!=\"POD\",image!=\"\"}[5m]))";
    }

    static String podMemoryExpr(String matcher) {
        return podMemoryExpr(matcher, "pod,container");
    }

    static String podMemoryExpr(String matcher, String grouping) {
        return "sum by (" + grouping + ") (container_memory_working_set_bytes{" + matcher + ",container!=\"\",container!=\"POD\",image!=\"\"})";
    }

    static String podMatcher(String namespace, List<String> names) {
        List<String> escaped = new ArrayList<>();
        for (String name : names) {
            escaped.add(reEscape(name).replace("\\-", "-"));
        }
        String pattern = "^(?:" + String.join("|", escaped) + ")$";
        return selector("namespace", namespace) + ",pod=~" + jsonQuote(pattern);
    }

    static List<VectorPoint> parseVector(List<JsonNode> result) {
        List<VectorPoint> points = new ArrayList<>();
        if (result == null) {
            return points;
        }
        for (JsonNode item : result) {
            if (item == null || !item.isObject()) {
                continue;
            }
            JsonNode value = item.get("value");
            if (value == null || !value.isArray() || value.size() != 2) {
                continue;
            }
            try {
                OffsetDateTime timestamp = toTimestamp(value.get(0));
                double number = toDoubleValue(value.get(1));
                Map<String, String> labels = new LinkedHashMap<>();
                JsonNode metric = item.get("metric");
                if (metric != null && metric.isObject()) {
                    metric.fields().forEachRemaining(entry -> {
                        JsonNode v = entry.getValue();
                        if (v != null && !v.isNull()) {
                            labels.put(entry.getKey(), v.asText());
                        }
                    });
                }
                points.add(new VectorPoint(labels, number, timestamp));
            } catch (NumberFormatException | ArithmeticException | DateTimeException ex) {
                // 忽略无法解析的坏点
            }
        }
        return points;
    }

    static List<Map<String, Object>> parseMatrix(List<JsonNode> result) {
        TreeMap<OffsetDateTime, Double> points = new TreeMap<>();
        if (result != null) {
            for (JsonNode item : result) {
                if (item == null || !item.isObject()) {
                    continue;
                }
                JsonNode values = item.get("values");
                if (values == null || !values.isArray()) {
                    continue;
                }
                for (JsonNode value : values) {
                    if (value == null || !value.isArray() || value.size() != 2) {
                        continue;
                    }
                    try {
                        OffsetDateTime timestamp = toTimestamp(value.get(0));
                        double number = toDoubleValue(value.get(1));
                        points.merge(timestamp, number, Double::sum);
                    } catch (NumberFormatException | ArithmeticException | DateTimeException ex) {
                        // 忽略无法解析的坏点
                    }
                }
            }
        }
        List<Map<String, Object>> samples = new ArrayList<>(points.size());
        for (Map.Entry<OffsetDateTime, Double> entry : points.entrySet()) {
            Map<String, Object> sample = new LinkedHashMap<>();
            sample.put("timestamp", entry.getKey());
            sample.put("value", entry.getValue());
            samples.add(sample);
        }
        return samples;
    }

    static VectorSum sumVector(List<JsonNode> result) {
        List<VectorPoint> points = parseVector(result);
        if (points.isEmpty()) {
            return new VectorSum(null, null);
        }
        double total = 0.0;
        OffsetDateTime maxTimestamp = null;
        for (VectorPoint point : points) {
            total += point.value();
            if (maxTimestamp == null || point.timestamp().isAfter(maxTimestamp)) {
                maxTimestamp = point.timestamp();
            }
        }
        return new VectorSum(total, maxTimestamp);
    }

    private List<Map<String, Object>> queryRangeSamples(String promql, OffsetDateTime start, OffsetDateTime end, long step) {
        return parseMatrix(prometheusClient.queryRange(promql, start, end, step));
    }

    private Map<String, Object> historyResult(
            String metric, String unit, OffsetDateTime start, OffsetDateTime end, long step, List<Map<String, Object>> samples) {
        List<Map<String, Object>> sliced = samples.size() > MAX_SAMPLES
                ? new ArrayList<>(samples.subList(0, MAX_SAMPLES))
                : samples;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("metric", metric);
        result.put("unit", unit);
        result.put("start", start);
        result.put("end", end);
        result.put("step_seconds", step);
        result.put("samples", sliced);
        return result;
    }

    private JsonNode deploymentTrackingSnapshot(String namespace, String deploymentName) {
        return collectorClient.get("/internal/v1/deployments/" + encodePath(namespace) + "/"
                + encodePath(deploymentName) + "/tracking-snapshot");
    }

    private static List<JsonNode> extractOwnedPods(JsonNode snapshot) {
        List<JsonNode> pods = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        JsonNode replicaSets = snapshot == null ? null : snapshot.get("replica_sets");
        if (replicaSets == null || !replicaSets.isArray()) {
            return pods;
        }
        for (JsonNode rs : replicaSets) {
            JsonNode rsPods = rs == null ? null : rs.get("pods");
            if (rsPods == null || !rsPods.isArray()) {
                continue;
            }
            for (JsonNode pod : rsPods) {
                if (pod == null || !pod.isObject()) {
                    continue;
                }
                String uid = pod.hasNonNull("uid") ? pod.get("uid").asText() : "";
                String dedupeKey = !uid.isEmpty() ? "uid:" + uid : "name:" + pod.path("name").asText("");
                if (seen.add(dedupeKey)) {
                    pods.add(pod);
                }
            }
        }
        return pods;
    }

    private static List<String> sortedPodNames(List<JsonNode> pods) {
        Set<String> names = new TreeSet<>();
        for (JsonNode pod : pods) {
            String name = pod.path("name").asText("");
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
        return new ArrayList<>(names);
    }

    private static Map<String, Point> promPointsByContainer(List<JsonNode> result) {
        Map<String, Point> containers = new LinkedHashMap<>();
        for (VectorPoint point : parseVector(result)) {
            String name = point.labels().get("container");
            if (name == null || name.isEmpty() || "POD".equals(name)) {
                continue;
            }
            Point old = containers.get(name);
            double value = point.value() + (old != null ? old.value() : 0.0);
            OffsetDateTime timestamp = old != null && old.timestamp().isAfter(point.timestamp())
                    ? old.timestamp() : point.timestamp();
            containers.put(name, new Point(value, timestamp));
        }
        return containers;
    }

    private static Map<String, Point> promPointsByPod(List<JsonNode> result) {
        Map<String, Point> pods = new LinkedHashMap<>();
        for (VectorPoint point : parseVector(result)) {
            String name = point.labels().get("pod");
            if (name == null || name.isEmpty()) {
                continue;
            }
            Point old = pods.get(name);
            double value = point.value() + (old != null ? old.value() : 0.0);
            OffsetDateTime timestamp = old != null && old.timestamp().isAfter(point.timestamp())
                    ? old.timestamp() : point.timestamp();
            pods.put(name, new Point(value, timestamp));
        }
        return pods;
    }

    private static double sumValues(Map<String, Point> map) {
        double total = 0.0;
        for (Point point : map.values()) {
            total += point.value();
        }
        return total;
    }

    private static OffsetDateTime maxTime(Map<String, Point> map) {
        return map.values().stream().map(Point::timestamp).max(Comparator.naturalOrder()).orElse(null);
    }

    private static Double quantitySum(List<JsonNode> nodes, String field, String resource) {
        double total = 0.0;
        int count = 0;
        for (JsonNode node : nodes) {
            JsonNode raw = node == null ? null : node.get(field);
            if (raw == null || !raw.isObject() || !raw.has(resource)) {
                continue;
            }
            JsonNode value = raw.get(resource);
            if (value == null || value.isNull()) {
                continue;
            }
            try {
                total += QuantityParser.parse(value.asText(), resource).doubleValue();
                count++;
            } catch (IllegalArgumentException ignored) {
                // 忽略非法 quantity
            }
        }
        return count > 0 ? total : null;
    }

    private static Map<String, Object> mv(Double value, String unit, OffsetDateTime timestamp) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("value", value);
        map.put("unit", unit);
        map.put("sample_time", timestamp);
        return map;
    }

    private static Map<String, String> toStringMap(JsonNode node) {
        if (node == null || !node.isObject()) {
            return Map.of();
        }
        Map<String, String> map = new LinkedHashMap<>();
        node.fields().forEachRemaining(entry -> {
            JsonNode v = entry.getValue();
            map.put(entry.getKey(), v == null || v.isNull() ? null : v.asText());
        });
        return map;
    }

    private static List<JsonNode> asList(JsonNode node) {
        List<JsonNode> list = new ArrayList<>();
        if (node != null && node.isArray()) {
            for (JsonNode item : node) {
                list.add(item);
            }
        }
        return list;
    }

    private static OffsetDateTime toTimestamp(JsonNode node) {
        BigDecimal seconds;
        if (node != null && node.isNumber()) {
            seconds = node.decimalValue();
        } else if (node != null && node.isTextual()) {
            seconds = new BigDecimal(node.asText().trim());
        } else {
            throw new NumberFormatException("Invalid timestamp");
        }
        long epochSec = seconds.setScale(0, RoundingMode.FLOOR).longValueExact();
        long nano = seconds.subtract(BigDecimal.valueOf(epochSec))
                .movePointRight(9)
                .setScale(0, RoundingMode.HALF_UP)
                .longValueExact();
        return OffsetDateTime.ofInstant(Instant.ofEpochSecond(epochSec, nano), ZoneOffset.UTC);
    }

    private static double toDoubleValue(JsonNode node) {
        if (node != null && node.isNumber()) {
            return node.doubleValue();
        }
        if (node != null && node.isTextual()) {
            return Double.parseDouble(node.asText().trim());
        }
        throw new NumberFormatException("Invalid numeric value");
    }

    private static String reEscape(String value) {
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (RE_SPECIAL_CHARS.indexOf(c) >= 0) {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static String encodePath(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static boolean isNonEmpty(String value) {
        return value != null && !value.isEmpty();
    }

    record Point(double value, OffsetDateTime timestamp) {
    }

    record VectorPoint(Map<String, String> labels, double value, OffsetDateTime timestamp) {
    }

    record VectorSum(Double value, OffsetDateTime timestamp) {
    }

    private record MetricSpec(String unit, Function<String, String> expression, String target) {
    }
}
