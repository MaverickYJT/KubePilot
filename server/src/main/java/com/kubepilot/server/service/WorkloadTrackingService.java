package com.kubepilot.server.service;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.fasterxml.jackson.databind.JsonNode;
import com.kubepilot.server.client.CollectorClient;
import com.kubepilot.server.validation.QuantityParser;
import org.springframework.stereotype.Service;

@Service
public class WorkloadTrackingService {
    private static final Instant MIN_CREATED_AT = Instant.parse("0001-01-01T00:00:00Z");

    private final CollectorClient collectorClient;

    public WorkloadTrackingService(CollectorClient collectorClient) {
        this.collectorClient = collectorClient;
    }

    public Map<String, Object> getTracking(String namespace, String name) {
        String path = "/internal/v1/deployments/" + encodePathPart(namespace) + "/"
                + encodePathPart(name) + "/tracking-snapshot";
        JsonNode snapshot = collectorClient.get(path);
        JsonNode deployment = child(snapshot, "deployment");

        List<JsonNode> rawSets = listItems(child(snapshot, "replica_sets"));
        boolean hasUnscheduled = false;
        for (JsonNode rs : rawSets) {
            for (JsonNode pod : listItems(child(rs, "pods"))) {
                if (isUnscheduledPod(pod)) {
                    hasUnscheduled = true;
                    break;
                }
            }
            if (hasUnscheduled) {
                break;
            }
        }
        List<JsonNode> candidateNodes = hasUnscheduled ? listItems(child(snapshot, "nodes")) : List.of();

        List<JsonNode> sortedSets = new ArrayList<>(rawSets);
        sortedSets.sort((a, b) -> {
            Instant ta = parseInstantOrDefault(textOrNull(child(a, "created_at")), MIN_CREATED_AT);
            Instant tb = parseInstantOrDefault(textOrNull(child(b, "created_at")), MIN_CREATED_AT);
            return tb.compareTo(ta);
        });

        List<Map<String, Object>> trackedSets = new ArrayList<>();
        for (JsonNode rs : sortedSets) {
            List<Map<String, Object>> pods = new ArrayList<>();
            for (JsonNode pod : listItems(child(rs, "pods"))) {
                pods.add(trackedPod(pod, candidateNodes));
            }
            Map<String, Object> rsMap = new LinkedHashMap<>();
            rsMap.put("name", textOrNull(child(rs, "name")));
            rsMap.put("uid", textOrNull(child(rs, "uid")));
            rsMap.put("created_at", textOrNull(child(rs, "created_at")));
            rsMap.put("deletion_timestamp", textOrNull(child(rs, "deletion_timestamp")));
            rsMap.put("desired_replicas", desiredReplicas(rs));
            rsMap.put("current_replicas", intValue(child(rs, "current_replicas"), 0));
            rsMap.put("ready_replicas", intValue(child(rs, "ready_replicas"), 0));
            rsMap.put("available_replicas", intValue(child(rs, "available_replicas"), 0));
            rsMap.put("pods", pods);
            trackedSets.add(rsMap);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", name);
        result.put("namespace", namespace);
        result.put("uid", textOrNull(child(deployment, "uid")));
        result.put("observed_at", OffsetDateTime.now(ZoneOffset.UTC));
        result.put("desired_replicas", desiredReplicas(deployment));
        result.put("current_replicas", intValue(child(deployment, "current_replicas"), 0));
        result.put("ready_replicas", intValue(child(deployment, "ready_replicas"), 0));
        result.put("available_replicas", intValue(child(deployment, "available_replicas"), 0));
        result.put("replica_sets", trackedSets);
        return result;
    }

    private Map<String, Object> trackedPod(JsonNode pod, List<JsonNode> candidateNodes) {
        JsonNode node = child(pod, "node");
        if (node != null && !node.isObject()) {
            node = null;
        }
        String phase = textOrDefault(child(pod, "phase"), "Unknown");
        JsonNode scheduled = findScheduledCondition(pod);

        List<Map<String, Object>> containers = new ArrayList<>();
        for (JsonNode container : listItems(child(pod, "containers"))) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("name", textOrNull(child(container, "name")));
            c.put("image", textOrNull(child(container, "image")));
            c.put("state", textOrNull(child(container, "state")));
            c.put("restart_count", intValue(child(container, "restart_count"), 0));
            c.put("ready", booleanValue(child(container, "ready"), false));
            c.put("waiting_reason", textOrNull(child(container, "waiting_reason")));
            c.put("waiting_message", textOrNull(child(container, "waiting_message")));
            containers.add(c);
        }

        List<Map<String, Object>> serializedEvents = new ArrayList<>();
        for (JsonNode event : listItems(child(pod, "events"))) {
            serializedEvents.add(trackedEvent(event));
        }
        serializedEvents.sort((a, b) -> {
            Instant ta = parseInstantOrDefault((String) a.get("last_timestamp"), Instant.EPOCH);
            Instant tb = parseInstantOrDefault((String) b.get("last_timestamp"), Instant.EPOCH);
            return tb.compareTo(ta);
        });

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", textOrNull(child(pod, "name")));
        result.put("namespace", textOrNull(child(pod, "namespace")));
        result.put("uid", textOrNull(child(pod, "uid")));
        result.put("replica_set_name", textOrNull(child(pod, "replica_set_name")));
        result.put("phase", phase);
        result.put("scheduled_condition", scheduled == null ? null : scheduledConditionMap(scheduled));
        result.put("node_name", textOrNull(child(pod, "node_name")));
        result.put("created_at", textOrNull(child(pod, "created_at")));
        result.put("start_time", textOrNull(child(pod, "start_time")));
        result.put("deletion_timestamp", textOrNull(child(pod, "deletion_timestamp")));
        result.put("containers", containers);
        result.put("node", node == null ? null : trackedNode(node));
        result.put("events", new ArrayList<>(serializedEvents.subList(0, Math.min(100, serializedEvents.size()))));
        result.put("diagnoses", diagnose(pod, phase, scheduled, serializedEvents, node, candidateNodes));
        return result;
    }

    private List<Map<String, Object>> diagnose(
            JsonNode pod,
            String phase,
            JsonNode scheduled,
            List<Map<String, Object>> events,
            JsonNode node,
            List<JsonNode> nodes) {
        List<Map<String, Object>> diagnoses = new ArrayList<>();
        boolean scheduledFalse = scheduled != null && "False".equals(textOrNull(child(scheduled, "status")));

        List<Map<String, Object>> failedEvents = new ArrayList<>();
        for (Map<String, Object> event : events) {
            if ("FailedScheduling".equals(event.get("reason"))) {
                failedEvents.add(event);
            }
        }

        if (!failedEvents.isEmpty()) {
            List<String> evidence = new ArrayList<>();
            for (Map<String, Object> event : failedEvents) {
                evidence.add(firstNonEmpty(
                        (String) event.get("message"), (String) event.get("reason"), "FailedScheduling"));
            }
            diagnoses.add(diagnosis(
                    "failed_scheduling", "error", "调度失败",
                    "Kubernetes Scheduler 报告 Pod 无法调度。", evidence));
        } else if (scheduledFalse) {
            diagnoses.add(diagnosis(
                    "unscheduled", "warning", "Pod 尚未调度",
                    textOrDefault(child(scheduled, "message"), "PodScheduled Condition 为 False；未发现 FailedScheduling Event。"),
                    List.of("PodScheduled=False", textOrDefault(child(scheduled, "reason"), "无 Condition reason"))));
        } else if ("Pending".equals(phase) && scheduled == null) {
            diagnoses.add(diagnosis(
                    "pending_not_proven_unschedulable", "info", "Pod 处于 Pending",
                    "Pending 本身不代表调度失败；当前没有可确认失败的 PodScheduled Condition 或 FailedScheduling Event。",
                    List.of("status.phase=Pending")));
        }

        if (scheduledFalse && node == null && !nodes.isEmpty()) {
            List<JsonNode> compatible = new ArrayList<>();
            for (JsonNode candidate : nodes) {
                if (nodeFits(pod, candidate)) {
                    compatible.add(candidate);
                }
            }
            if (compatible.isEmpty()) {
                List<String> evidence = new ArrayList<>();
                evidence.add("检查节点数：" + nodes.size());
                evidence.add("包含 Node Selector、Required Node Affinity 与污点容忍");
                for (JsonNode candidate : nodes) {
                    for (JsonNode taint : listItems(child(candidate, "taints"))) {
                        String effect = textOrNull(child(taint, "effect"));
                        if ("NoSchedule".equals(effect) || "NoExecute".equals(effect)) {
                            String key = textOrDefault(child(taint, "key"), "");
                            String value = textOrDefault(child(taint, "value"), "");
                            evidence.add(key + "=" + value + ":" + effect);
                        }
                    }
                }
                diagnoses.add(diagnosis(
                        "no_node_matches_scheduling_constraints", "warning", "当前没有节点满足静态调度条件",
                        "按当前 Node Labels、Required Node Affinity 和 NoSchedule/NoExecute Taints 检查，没有候选节点满足这些条件；这是快照分析，Scheduler Event 才是调度失败的直接证据。",
                        evidence));
            } else {
                List<String> exceeded = new ArrayList<>();
                for (JsonNode candidate : compatible) {
                    exceeded.addAll(podRequestExceedsNode(pod, candidate));
                }
                if (!exceeded.isEmpty()) {
                    diagnoses.add(diagnosis(
                            "pod_request_exceeds_node_allocatable", "warning", "Pod 单体资源请求超过候选节点可分配量",
                            "当前 request 与 Node Allocatable 对比显示该 Pod 单独也无法放入这些候选节点；并未计算已分配 Pod 的 requests，因此不代表完整的 Scheduler 资源结论。",
                            exceeded));
                }
            }
        } else if (scheduledFalse && node == null) {
            JsonNode nodeSelector = child(pod, "node_selector");
            boolean hasNodeSelector = nodeSelector != null && nodeSelector.isObject() && !nodeSelector.isEmpty();
            JsonNode nodeAffinityTerms = child(pod, "node_affinity_required_terms");
            boolean hasNodeAffinity = nodeAffinityTerms != null && !nodeAffinityTerms.isNull();
            JsonNode tolerations = child(pod, "tolerations");
            boolean hasTolerations = tolerations != null && tolerations.isArray() && !tolerations.isEmpty();
            if (hasNodeSelector || hasNodeAffinity || hasTolerations) {
                diagnoses.add(diagnosis(
                        "scheduling_constraints_present", "info", "Pod 配置了调度约束",
                        "Node Selector、Node Affinity 或 Tolerations 可能影响候选节点；需结合 Scheduler Event 原文确认。",
                        List.of("读取到 PodSpec 调度约束")));
            }
        }

        if (node != null) {
            String nodeName = textOrDefault(child(node, "name"), "");
            boolean ready = booleanValue(child(node, "ready"), false);
            boolean schedulable = booleanValue(child(node, "schedulable"), false);
            if (!ready) {
                diagnoses.add(diagnosis(
                        "assigned_node_not_ready", "warning", "目标节点未就绪",
                        "Pod 当前绑定的 Node " + nodeName + " 未报告 Ready=True。",
                        List.of("Node Ready Condition 未为 True")));
            }
            if (!schedulable) {
                diagnoses.add(diagnosis(
                        "assigned_node_unschedulable", "warning", "目标节点不可调度",
                        "Node " + nodeName + " 标记为 unschedulable。",
                        List.of("spec.unschedulable=true")));
            }
            List<JsonNode> untolerated = new ArrayList<>();
            for (JsonNode taint : listItems(child(node, "taints"))) {
                String effect = textOrNull(child(taint, "effect"));
                if (("NoSchedule".equals(effect) || "NoExecute".equals(effect))
                        && !tolerates(taint, child(pod, "tolerations"))) {
                    untolerated.add(taint);
                }
            }
            if (!untolerated.isEmpty()) {
                List<String> evidence = new ArrayList<>();
                for (JsonNode taint : untolerated) {
                    String key = textOrDefault(child(taint, "key"), "");
                    String value = textOrDefault(child(taint, "value"), "");
                    String effect = textOrDefault(child(taint, "effect"), "");
                    evidence.add(key + "=" + value + ":" + effect);
                }
                diagnoses.add(diagnosis(
                        "node_taint_without_toleration", "warning", "节点污点未被容忍",
                        "当前 Node 有未匹配的 NoSchedule/NoExecute 污点；对已绑定 Pod 仅作为状态提示，不代表本次调度的历史原因。",
                        evidence));
            }
            Map<String, String> allocatable = stringMap(child(node, "allocatable"));
            Map<String, BigDecimal> requests = resourceQuantities(pod);
            List<String> exhausted = new ArrayList<>();
            for (Map.Entry<String, BigDecimal> entry : requests.entrySet()) {
                String resource = entry.getKey();
                BigDecimal requested = entry.getValue();
                String allocatableRaw = allocatable.get(resource);
                BigDecimal available = null;
                if (allocatableRaw != null) {
                    try {
                        available = QuantityParser.parse(allocatableRaw, resource);
                    } catch (IllegalArgumentException ignored) {
                        available = null;
                    }
                }
                if (available != null && requested.compareTo(available) >= 0) {
                    exhausted.add(resource + " request=" + formatG(requested) + "，allocatable=" + allocatableRaw);
                }
            }
            if (!exhausted.isEmpty()) {
                diagnoses.add(diagnosis(
                        "request_at_or_above_allocatable", "warning", "资源请求达到或超过节点可分配量",
                        "该比较仅使用 Pod 单体 request 与 Node Allocatable，不包含已分配 Pod 的 requests，因此不能据此判定集群资源不足。",
                        exhausted));
            }
        }
        return diagnoses;
    }

    private boolean tolerates(JsonNode taint, JsonNode tolerations) {
        String taintKey = textOrNull(child(taint, "key"));
        String taintValue = textOrNull(child(taint, "value"));
        String taintEffect = textOrNull(child(taint, "effect"));
        for (JsonNode toleration : listItems(tolerations)) {
            String key = textOrDefault(child(toleration, "key"), "");
            String effect = textOrDefault(child(toleration, "effect"), "");
            String operator = textOrDefault(child(toleration, "operator"), "Equal");
            String value = textOrDefault(child(toleration, "value"), "");
            if (!effect.isEmpty() && !effect.equals(taintEffect)) {
                continue;
            }
            if ("Exists".equals(operator) && (key.isEmpty() || key.equals(taintKey))) {
                return true;
            }
            if ("Equal".equals(operator) && key.equals(taintKey)
                    && value.equals(taintValue == null ? "" : taintValue)) {
                return true;
            }
        }
        return false;
    }

    private boolean selectorTermMatches(JsonNode term, Map<String, String> labels, String nodeName) {
        List<JsonNode> requirements = new ArrayList<>(listItems(child(term, "match_expressions")));
        requirements.addAll(listItems(child(term, "match_fields")));
        if (requirements.isEmpty()) {
            return false;
        }
        for (JsonNode requirement : requirements) {
            String key = textOrNull(child(requirement, "key"));
            String actual = "metadata.name".equals(key) ? nodeName : labels.get(key);
            List<String> values = stringList(child(requirement, "values"));
            String operator = textOrNull(child(requirement, "operator"));
            if ("In".equals(operator) && (actual == null || !values.contains(actual))) {
                return false;
            }
            if ("NotIn".equals(operator) && values.contains(actual)) {
                return false;
            }
            if ("Exists".equals(operator) && actual == null) {
                return false;
            }
            if ("DoesNotExist".equals(operator) && actual != null) {
                return false;
            }
            if ("Gt".equals(operator) || "Lt".equals(operator)) {
                long left;
                long right;
                try {
                    if (actual == null || values.isEmpty() || values.get(0) == null) {
                        return false;
                    }
                    left = Long.parseLong(actual.trim());
                    right = Long.parseLong(values.get(0).trim());
                } catch (NumberFormatException ex) {
                    return false;
                }
                if (("Gt".equals(operator) && left <= right) || ("Lt".equals(operator) && left >= right)) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean requiredAffinityMatches(JsonNode pod, Map<String, String> labels, String nodeName) {
        JsonNode terms = child(pod, "node_affinity_required_terms");
        List<JsonNode> termList = listItems(terms);
        if (termList.isEmpty()) {
            return true;
        }
        for (JsonNode term : termList) {
            if (selectorTermMatches(term, labels, nodeName)) {
                return true;
            }
        }
        return false;
    }

    private boolean nodeFits(JsonNode pod, JsonNode node) {
        if (!booleanValue(child(node, "ready"), false)) {
            return false;
        }
        if (!booleanValue(child(node, "schedulable"), false)) {
            return false;
        }
        Map<String, String> labels = stringMap(child(node, "labels"));
        for (Map.Entry<String, String> entry : stringMap(child(pod, "node_selector")).entrySet()) {
            if (!Objects.equals(labels.get(entry.getKey()), entry.getValue())) {
                return false;
            }
        }
        if (!requiredAffinityMatches(pod, labels, textOrDefault(child(node, "name"), ""))) {
            return false;
        }
        for (JsonNode taint : listItems(child(node, "taints"))) {
            String effect = textOrNull(child(taint, "effect"));
            if (("NoSchedule".equals(effect) || "NoExecute".equals(effect)) && !tolerates(taint, child(pod, "tolerations"))) {
                return false;
            }
        }
        return true;
    }

    private Map<String, BigDecimal> resourceQuantities(JsonNode pod) {
        Map<String, BigDecimal> totals = new LinkedHashMap<>();
        for (JsonNode container : listItems(child(pod, "containers"))) {
            JsonNode requests = child(container, "requests");
            if (requests == null || !requests.isObject()) {
                continue;
            }
            Iterator<Map.Entry<String, JsonNode>> fields = requests.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String name = entry.getKey();
                if (!"cpu".equals(name) && !"memory".equals(name)) {
                    continue;
                }
                String raw = textOrNull(entry.getValue());
                try {
                    BigDecimal amount = QuantityParser.parse(raw, name);
                    totals.put(name, totals.getOrDefault(name, BigDecimal.ZERO).add(amount));
                } catch (IllegalArgumentException ignored) {
                    // Skip invalid quantities like the Python implementation.
                }
            }
        }
        return totals;
    }

    private List<String> podRequestExceedsNode(JsonNode pod, JsonNode node) {
        Map<String, BigDecimal> requests = resourceQuantities(pod);
        Map<String, String> allocatable = stringMap(child(node, "allocatable"));
        String nodeName = textOrDefault(child(node, "name"), "");
        List<String> exceeded = new ArrayList<>();
        for (Map.Entry<String, BigDecimal> entry : requests.entrySet()) {
            String resource = entry.getKey();
            BigDecimal requested = entry.getValue();
            String allocatableRaw = allocatable.get(resource);
            if (allocatableRaw == null) {
                continue;
            }
            BigDecimal available;
            try {
                available = QuantityParser.parse(allocatableRaw, resource);
            } catch (IllegalArgumentException ex) {
                continue;
            }
            if (requested.compareTo(available) > 0) {
                exceeded.add(nodeName + ": " + resource + " request=" + formatDecimalStr(requested)
                        + " > allocatable=" + allocatableRaw);
            }
        }
        return exceeded;
    }

    private Map<String, Object> trackedNode(JsonNode node) {
        List<Map<String, Object>> taints = new ArrayList<>();
        for (JsonNode taint : listItems(child(node, "taints"))) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", textOrNull(child(taint, "key")));
            item.put("value", textOrNull(child(taint, "value")));
            item.put("effect", textOrNull(child(taint, "effect")));
            taints.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", textOrNull(child(node, "name")));
        result.put("ready", booleanValue(child(node, "ready"), false));
        result.put("schedulable", booleanValue(child(node, "schedulable"), false));
        result.put("allocatable", stringMap(child(node, "allocatable")));
        result.put("taints", taints);
        return result;
    }

    private Map<String, Object> trackedEvent(JsonNode event) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("uid", textOrNull(child(event, "uid")));
        result.put("type", textOrNull(child(event, "type")));
        result.put("reason", textOrNull(child(event, "reason")));
        result.put("message", textOrNull(child(event, "message")));
        result.put("first_timestamp", textOrNull(child(event, "first_timestamp")));
        result.put("last_timestamp", textOrNull(child(event, "last_timestamp")));
        int count = intValue(child(event, "count"), 1);
        result.put("count", count == 0 ? 1 : count);
        result.put("source", textOrNull(child(event, "source")));
        return result;
    }

    private Map<String, Object> scheduledConditionMap(JsonNode scheduled) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", textOrDefault(child(scheduled, "status"), ""));
        result.put("reason", textOrNull(child(scheduled, "reason")));
        result.put("message", textOrNull(child(scheduled, "message")));
        result.put("last_transition_time", textOrNull(child(scheduled, "last_transition_time")));
        return result;
    }

    private Map<String, Object> diagnosis(String code, String severity, String title, String message, List<String> evidence) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("code", code);
        result.put("severity", severity);
        result.put("title", title);
        result.put("message", message);
        result.put("evidence", evidence);
        return result;
    }

    private JsonNode findScheduledCondition(JsonNode pod) {
        JsonNode scheduled = child(pod, "scheduled_condition");
        if (scheduled != null && scheduled.isObject()) {
            return scheduled;
        }
        for (JsonNode condition : listItems(child(pod, "conditions"))) {
            if ("PodScheduled".equals(textOrNull(child(condition, "type")))) {
                return condition;
            }
        }
        return null;
    }

    private boolean isUnscheduledPod(JsonNode pod) {
        if (textOrNull(child(pod, "node_name")) != null) {
            return false;
        }
        JsonNode conditions = child(pod, "conditions");
        if (conditions != null && conditions.isArray()) {
            for (JsonNode condition : listItems(conditions)) {
                if ("PodScheduled".equals(textOrNull(child(condition, "type")))
                        && "False".equals(textOrNull(child(condition, "status")))) {
                    return true;
                }
            }
            return false;
        }
        JsonNode scheduled = findScheduledCondition(pod);
        return scheduled != null && "False".equals(textOrNull(child(scheduled, "status")));
    }

    private static int desiredReplicas(JsonNode node) {
        JsonNode desired = child(node, "desired_replicas");
        if (desired != null && !desired.isNull()) {
            return intValue(desired, 0);
        }
        return intValue(child(node, "replicas"), 0);
    }

    private static JsonNode child(JsonNode node, String field) {
        return node == null ? null : node.get(field);
    }

    private static List<JsonNode> listItems(JsonNode node) {
        List<JsonNode> items = new ArrayList<>();
        if (node != null && node.isArray()) {
            for (JsonNode item : node) {
                if (item != null && !item.isNull()) {
                    items.add(item);
                }
            }
        }
        return items;
    }

    private static List<String> stringList(JsonNode node) {
        List<String> items = new ArrayList<>();
        for (JsonNode item : listItems(node)) {
            items.add(textOrNull(item));
        }
        return items;
    }

    private static Map<String, String> stringMap(JsonNode node) {
        Map<String, String> result = new LinkedHashMap<>();
        if (node != null && node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                result.put(entry.getKey(), textOrNull(entry.getValue()));
            }
        }
        return result;
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        return node.asText();
    }

    private static String textOrDefault(JsonNode node, String defaultValue) {
        String value = textOrNull(node);
        return value == null || value.isEmpty() ? defaultValue : value;
    }

    private static int intValue(JsonNode node, int defaultValue) {
        return node == null || node.isNull() ? defaultValue : node.asInt(defaultValue);
    }

    private static boolean booleanValue(JsonNode node, boolean defaultValue) {
        if (node == null || node.isNull()) {
            return defaultValue;
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        return node.asBoolean(defaultValue);
    }

    private static String firstNonEmpty(String... values) {
        for (String value : values) {
            if (value != null && !value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    private static String formatDecimalStr(BigDecimal value) {
        return value.toString();
    }

    private static String formatG(BigDecimal value) {
        return value.toString().replace('E', 'e');
    }

    private static Instant parseInstantOrDefault(String value, Instant defaultValue) {
        if (value == null || value.isEmpty()) {
            return defaultValue;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException ex) {
            try {
                return OffsetDateTime.parse(value).toInstant();
            } catch (DateTimeParseException ignored) {
                return defaultValue;
            }
        }
    }

    private static String encodePathPart(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
