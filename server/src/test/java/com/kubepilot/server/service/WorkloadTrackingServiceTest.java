package com.kubepilot.server.service;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.kubepilot.server.client.CollectorClient;
import com.kubepilot.server.error.KubernetesRequestException;
import com.kubepilot.server.error.KubernetesUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkloadTrackingServiceTest {
    private static final Set<String> TOP_KEYS = Set.of(
            "name", "namespace", "uid", "observed_at",
            "desired_replicas", "current_replicas", "ready_replicas", "available_replicas", "replica_sets");
    private static final Set<String> RS_KEYS = Set.of(
            "name", "uid", "created_at", "deletion_timestamp",
            "desired_replicas", "current_replicas", "ready_replicas", "available_replicas", "pods");
    private static final Set<String> POD_KEYS = Set.of(
            "name", "namespace", "uid", "replica_set_name", "phase", "scheduled_condition",
            "node_name", "created_at", "start_time", "deletion_timestamp",
            "containers", "node", "events", "diagnoses");
    private static final Set<String> CONTAINER_KEYS = Set.of(
            "name", "image", "state", "restart_count", "ready", "waiting_reason", "waiting_message");
    private static final Set<String> NODE_KEYS = Set.of("name", "ready", "schedulable", "allocatable", "taints");
    private static final Set<String> CONDITION_KEYS = Set.of("status", "reason", "message", "last_transition_time");
    private static final Set<String> EVENT_KEYS = Set.of(
            "uid", "type", "reason", "message", "first_timestamp", "last_timestamp", "count", "source");
    private static final Set<String> DIAGNOSIS_KEYS = Set.of("code", "severity", "title", "message", "evidence");

    private final ObjectMapper objectMapper = new ObjectMapper();
    private CollectorClient collectorClient;
    private WorkloadTrackingService service;

    @BeforeEach
    void setUp() {
        collectorClient = mock(CollectorClient.class);
        service = new WorkloadTrackingService(collectorClient);
    }

    @Test
    void outputsExactFieldSetsAndOmitsInternalFields() {
        ObjectNode snapshot = baseSnapshot();
        snapshot.putObject("deployment")
                .put("name", "internal-name")
                .put("namespace", "internal-ns")
                .put("uid", "dep-uid")
                .put("replicas", 3)
                .put("desired_replicas", 3)
                .put("current_replicas", 2)
                .put("ready_replicas", 1)
                .put("available_replicas", 1);

        ObjectNode node = node("node-a", true, true, Map.of("disktype", "ssd"));
        node.putObject("allocatable").put("cpu", "4").put("memory", "8Gi");
        ArrayNode taints = node.putArray("taints");
        taints.addObject().put("key", "k1").put("value", "v1").put("effect", "NoSchedule").put("extra", "x");
        taints.addObject().put("key", "k2").putNull("value").put("effect", "NoExecute");

        ObjectNode pod = basePod("pod-a", "pod-uid-1");
        pod.put("node_name", "node-a");
        pod.set("node", node);
        pod.set("scheduled_condition", scheduled("True", "", "", "2026-12-01T00:00:00Z"));
        ArrayNode containers = pod.putArray("containers");
        ObjectNode container = containers.addObject();
        container.put("name", "app");
        container.put("image", "example:v1");
        container.put("state", "waiting");
        container.put("waiting_reason", "ContainerCreating");
        container.put("waiting_message", "pulling");
        container.put("restart_count", 2);
        container.put("ready", false);
        container.putObject("requests").put("cpu", "100m");
        pod.putArray("events").add(event("ev-1", "Normal", "Scheduled", "ok", "2026-12-01T00:01:00Z", 3));

        ArrayNode rsList = snapshot.putArray("replica_sets");
        ObjectNode rs = rs("web-1", "rs-uid-1", "2026-12-01T00:00:00Z");
        rs.putArray("pods").add(pod);
        rsList.add(rs);

        stubSnapshot(snapshot);
        Map<String, Object> result = service.getTracking("kubepilot", "web");

        assertEquals(TOP_KEYS, result.keySet());
        assertEquals("web", result.get("name"));
        assertEquals("kubepilot", result.get("namespace"));
        assertEquals("dep-uid", result.get("uid"));
        assertInstanceOf(OffsetDateTime.class, result.get("observed_at"));
        assertEquals(3, result.get("desired_replicas"));
        assertEquals(2, result.get("current_replicas"));
        assertEquals(1, result.get("ready_replicas"));

        Map<String, Object> rsOut = listOfMaps(result.get("replica_sets")).get(0);
        assertEquals(RS_KEYS, rsOut.keySet());
        assertEquals("web-1", rsOut.get("name"));

        Map<String, Object> podOut = listOfMaps(rsOut.get("pods")).get(0);
        assertEquals(POD_KEYS, podOut.keySet());
        assertEquals("pod-a", podOut.get("name"));
        assertEquals("Pending", podOut.get("phase"));
        assertEquals("2026-12-01T00:00:00Z", podOut.get("created_at"));
        assertNull(podOut.get("start_time"));
        assertNull(podOut.get("deletion_timestamp"));

        Map<String, Object> condition = mapValue(podOut.get("scheduled_condition"));
        assertEquals(CONDITION_KEYS, condition.keySet());
        assertEquals("True", condition.get("status"));

        Map<String, Object> containerOut = listOfMaps(podOut.get("containers")).get(0);
        assertEquals(CONTAINER_KEYS, containerOut.keySet());
        assertFalse(containerOut.containsKey("requests"));
        assertEquals(2, containerOut.get("restart_count"));
        assertEquals(false, containerOut.get("ready"));
        assertEquals("ContainerCreating", containerOut.get("waiting_reason"));

        Map<String, Object> nodeOut = mapValue(podOut.get("node"));
        assertEquals(NODE_KEYS, nodeOut.keySet());
        assertFalse(nodeOut.containsKey("labels"));
        List<Map<String, Object>> taintsOut = listOfMaps(nodeOut.get("taints"));
        assertEquals(Set.of("key", "value", "effect"), taintsOut.get(0).keySet());
        assertNull(taintsOut.get(1).get("value"));

        Map<String, Object> eventOut = listOfMaps(podOut.get("events")).get(0);
        assertEquals(EVENT_KEYS, eventOut.keySet());
        assertEquals(3, eventOut.get("count"));

        List<Map<String, Object>> diagnoses = listOfMaps(podOut.get("diagnoses"));
        assertFalse(diagnoses.isEmpty());
        for (Map<String, Object> d : diagnoses) {
            assertEquals(DIAGNOSIS_KEYS, d.keySet());
        }
    }

    @Test
    void failedSchedulingTakesPrecedenceOverUnscheduled() {
        ObjectNode snapshot = baseSnapshot();
        ObjectNode pod = unscheduledPod("pod-1");
        pod.putObject("node_selector");
        ArrayNode events = pod.putArray("events");
        events.add(event("ev-old", "Warning", "FailedScheduling", "old message", "2026-12-01T00:00:01Z", 1));
        events.add(event("ev-empty", "Warning", "FailedScheduling", "", "2026-12-01T00:00:03Z", 1));
        events.add(event("ev-normal", "Normal", "Scheduled", "scheduled ok", "2026-12-01T00:00:05Z", 1));
        events.add(event("ev-new", "Warning", "FailedScheduling", "0/3 nodes are available: Insufficient cpu",
                "2026-12-01T00:00:04Z", 1));

        stubSnapshot(snapshotWithPod(pod, new ArrayNode(objectMapper.getNodeFactory())));

        Map<String, Object> podOut = firstPod(service.getTracking("kubepilot", "web"));
        List<Map<String, Object>> diagnoses = listOfMaps(podOut.get("diagnoses"));
        assertEquals(List.of("failed_scheduling"), codes(diagnoses));

        Map<String, Object> d = diagnoses.get(0);
        assertEquals("error", d.get("severity"));
        assertEquals("调度失败", d.get("title"));
        assertEquals("Kubernetes Scheduler 报告 Pod 无法调度。", d.get("message"));
        assertEquals(List.of(
                "0/3 nodes are available: Insufficient cpu",
                "FailedScheduling",
                "old message"), d.get("evidence"));
    }

    @Test
    void unscheduledPodStaticConstraintsAndRequestBranches() {
        ObjectNode nodeA = node("node-a", false, true, Map.of("disktype", "ssd"));
        ObjectNode nodeB = node("node-b", true, true, Map.of("disktype", "hdd"));
        ObjectNode nodeC = node("node-c", true, true, Map.of("disktype", "ssd"));
        nodeC.putArray("taints").addObject().put("key", "dedicated").put("value", "gpu").put("effect", "NoSchedule");

        ObjectNode podA = unscheduledPod("pod-a");
        ((ObjectNode) podA.get("scheduled_condition")).put("message", "").put("reason", "");
        ObjectNode snapshot1 = snapshotWithPod(podA, nodesArray(nodeA, nodeB, nodeC));
        stubSnapshot(snapshot1);
        Map<String, Object> pod1 = firstPod(service.getTracking("kubepilot", "web"));
        List<Map<String, Object>> diagnoses1 = listOfMaps(pod1.get("diagnoses"));
        assertEquals(List.of("unscheduled", "no_node_matches_scheduling_constraints"), codes(diagnoses1));
        assertEquals("warning", diagnoses1.get(0).get("severity"));
        assertEquals("Pod 尚未调度", diagnoses1.get(0).get("title"));
        assertEquals("PodScheduled Condition 为 False；未发现 FailedScheduling Event。", diagnoses1.get(0).get("message"));
        assertEquals(List.of("PodScheduled=False", "无 Condition reason"), diagnoses1.get(0).get("evidence"));

        assertEquals("warning", diagnoses1.get(1).get("severity"));
        assertEquals("当前没有节点满足静态调度条件", diagnoses1.get(1).get("title"));
        assertEquals("按当前 Node Labels、Required Node Affinity 和 NoSchedule/NoExecute Taints 检查，没有候选节点满足这些条件；这是快照分析，Scheduler Event 才是调度失败的直接证据。",
                diagnoses1.get(1).get("message"));
        assertEquals(List.of(
                "检查节点数：3",
                "包含 Node Selector、Required Node Affinity 与污点容忍",
                "dedicated=gpu:NoSchedule"), diagnoses1.get(1).get("evidence"));

        ObjectNode fitSmall = node("node-small", true, true, Map.of("disktype", "ssd"));
        fitSmall.putObject("allocatable").put("cpu", "2");
        ObjectNode fitLarge = node("node-large", true, true, Map.of("disktype", "ssd"));
        fitLarge.putObject("allocatable").put("cpu", "16");
        ObjectNode snapshot2 = snapshotWithPod(unscheduledPod("pod-a"), nodesArray(fitSmall, fitLarge));
        stubSnapshot(snapshot2);
        List<Map<String, Object>> diagnoses2 = listOfMaps(firstPod(service.getTracking("kubepilot", "web")).get("diagnoses"));
        assertEquals(List.of("unscheduled", "pod_request_exceeds_node_allocatable"), codes(diagnoses2));
        assertEquals("Pod 单体资源请求超过候选节点可分配量", diagnoses2.get(1).get("title"));
        assertEquals("当前 request 与 Node Allocatable 对比显示该 Pod 单独也无法放入这些候选节点；并未计算已分配 Pod 的 requests，因此不代表完整的 Scheduler 资源结论。",
                diagnoses2.get(1).get("message"));
        assertEquals(List.of("node-small: cpu request=4 > allocatable=2"), diagnoses2.get(1).get("evidence"));

        ObjectNode snapshot3 = snapshotWithPod(unscheduledPod("pod-a"), nodesArray(fitLarge));
        stubSnapshot(snapshot3);
        List<Map<String, Object>> diagnoses3 = listOfMaps(firstPod(service.getTracking("kubepilot", "web")).get("diagnoses"));
        assertEquals(List.of("unscheduled"), codes(diagnoses3));
    }

    @Test
    void schedulingConstraintsPresentWhenNoCandidateNodesPassed() {
        ObjectNode podWithSelector = unscheduledPod("pod-selector");
        stubSnapshot(snapshotWithPod(podWithSelector, nodesArray()));
        List<Map<String, Object>> diagnoses1 = listOfMaps(firstPod(service.getTracking("kubepilot", "web")).get("diagnoses"));
        assertEquals(List.of("unscheduled", "scheduling_constraints_present"), codes(diagnoses1));
        assertEquals("info", diagnoses1.get(1).get("severity"));
        assertEquals("Pod 配置了调度约束", diagnoses1.get(1).get("title"));
        assertEquals("Node Selector、Node Affinity 或 Tolerations 可能影响候选节点；需结合 Scheduler Event 原文确认。",
                diagnoses1.get(1).get("message"));
        assertEquals(List.of("读取到 PodSpec 调度约束"), diagnoses1.get(1).get("evidence"));

        ObjectNode boundMissingNode = unscheduledPod("pod-bound-missing");
        boundMissingNode.put("node_name", "missing-node");
        boundMissingNode.putNull("node");
        ObjectNode healthyNode = node("healthy", true, true, Map.of("disktype", "ssd"));
        ObjectNode snapshot = snapshotWithPod(boundMissingNode, nodesArray(healthyNode));
        stubSnapshot(snapshot);
        List<Map<String, Object>> diagnoses2 = listOfMaps(firstPod(service.getTracking("kubepilot", "web")).get("diagnoses"));
        assertEquals(List.of("unscheduled", "scheduling_constraints_present"), codes(diagnoses2));

        ObjectNode affinityOnlyPod = unscheduledPod("pod-affinity-only");
        affinityOnlyPod.putObject("node_selector");
        affinityOnlyPod.putArray("node_affinity_required_terms");
        stubSnapshot(snapshotWithPod(affinityOnlyPod, nodesArray()));
        List<Map<String, Object>> diagnoses3 = listOfMaps(firstPod(service.getTracking("kubepilot", "web")).get("diagnoses"));
        assertEquals(List.of("unscheduled", "scheduling_constraints_present"), codes(diagnoses3));
    }

    @Test
    void boundNodeDiagnosticsOrderEvidenceAndTolerations() {
        ObjectNode node = node("node-bound", false, false, Map.of("app", "web"));
        ObjectNode allocatable = node.putObject("allocatable");
        allocatable.put("cpu", "4").put("memory", "16Gi");
        ArrayNode taints = node.putArray("taints");
        taints.addObject().put("key", "dedicated").put("value", "gpu").put("effect", "NoSchedule");
        taints.addObject().put("key", "prefer-only").put("value", "").put("effect", "PreferNoSchedule");
        taints.addObject().put("key", "exec-taint").putNull("value").put("effect", "NoExecute");

        ObjectNode pod = basePod("bound-pod", "pod-bound-uid");
        pod.put("phase", "Running");
        pod.put("node_name", "node-bound");
        pod.set("node", node);
        pod.putArray("conditions");
        pod.putNull("scheduled_condition");
        ArrayNode containers = pod.putArray("containers");
        containers.addObject().put("name", "app").put("image", "img").putNull("state")
                .put("restart_count", 0).put("ready", true)
                .putObject("requests").put("cpu", "4").put("memory", "8Gi").put("bad", "not-a-quantity");
        containers.addObject().put("name", "sidecar").put("image", "img2")
                .putObject("requests").put("cpu", "bad-cpu");

        stubSnapshot(snapshotWithPod(pod, nodesArray(node)));
        Map<String, Object> podOut1 = firstPod(service.getTracking("kubepilot", "web"));
        List<Map<String, Object>> d1 = listOfMaps(podOut1.get("diagnoses"));
        assertEquals(List.of(
                "assigned_node_not_ready",
                "assigned_node_unschedulable",
                "node_taint_without_toleration",
                "request_at_or_above_allocatable"), codes(d1));

        assertEquals("目标节点未就绪", d1.get(0).get("title"));
        assertEquals("Pod 当前绑定的 Node node-bound 未报告 Ready=True。", d1.get(0).get("message"));
        assertEquals(List.of("Node Ready Condition 未为 True"), d1.get(0).get("evidence"));

        assertEquals("目标节点不可调度", d1.get(1).get("title"));
        assertEquals("Node node-bound 标记为 unschedulable。", d1.get(1).get("message"));
        assertEquals(List.of("spec.unschedulable=true"), d1.get(1).get("evidence"));

        assertEquals("节点污点未被容忍", d1.get(2).get("title"));
        assertEquals("当前 Node 有未匹配的 NoSchedule/NoExecute 污点；对已绑定 Pod 仅作为状态提示，不代表本次调度的历史原因。",
                d1.get(2).get("message"));
        assertEquals(List.of("dedicated=gpu:NoSchedule", "exec-taint=:NoExecute"), d1.get(2).get("evidence"));

        assertEquals("资源请求达到或超过节点可分配量", d1.get(3).get("title"));
        assertEquals("该比较仅使用 Pod 单体 request 与 Node Allocatable，不包含已分配 Pod 的 requests，因此不能据此判定集群资源不足。",
                d1.get(3).get("message"));
        assertEquals(List.of("cpu request=4，allocatable=4"), d1.get(3).get("evidence"));

        ArrayNode tolerations = pod.putArray("tolerations");
        tolerations.addObject().put("key", "dedicated").put("value", "gpu").put("effect", "NoSchedule");
        tolerations.addObject().put("key", "exec-taint").put("operator", "Exists").put("effect", "NoExecute");
        stubSnapshot(snapshotWithPod(pod, nodesArray(node)));
        List<Map<String, Object>> d2 = listOfMaps(firstPod(service.getTracking("kubepilot", "web")).get("diagnoses"));
        assertEquals(List.of(
                "assigned_node_not_ready",
                "assigned_node_unschedulable",
                "request_at_or_above_allocatable"), codes(d2));

        ObjectNode pendingPod = basePod("pending-empty", "pod-pending");
        pendingPod.putArray("conditions");
        pendingPod.putNull("scheduled_condition");
        pendingPod.putArray("containers");
        stubSnapshot(snapshotWithPod(pendingPod, nodesArray()));
        List<Map<String, Object>> d3 = listOfMaps(firstPod(service.getTracking("kubepilot", "web")).get("diagnoses"));
        assertEquals(List.of("pending_not_proven_unschedulable"), codes(d3));
        assertEquals("info", d3.get(0).get("severity"));
        assertEquals("Pod 处于 Pending", d3.get(0).get("title"));
        assertEquals("Pending 本身不代表调度失败；当前没有可确认失败的 PodScheduled Condition 或 FailedScheduling Event。",
                d3.get(0).get("message"));
        assertEquals(List.of("status.phase=Pending"), d3.get(0).get("evidence"));
    }

    @Test
    void sortsReplicaSetsAndEventsAndTruncatesEventsTo100() {
        ObjectNode snapshot = baseSnapshot();
        ArrayNode rsList = snapshot.putArray("replica_sets");
        rsList.add(rsWithNoPods(rs("rs-null", "rs-u-null", null)));
        rsList.add(rsWithNoPods(rs("rs-old", "rs-u-old", "2026-12-01T00:00:00Z")));
        rsList.add(rsWithNoPods(rs("rs-new", "rs-u-new", "2026-12-03T00:00:00Z")));
        rsList.add(rsWithNoPods(rs("rs-mid", "rs-u-mid", "2026-12-02T00:00:00Z")));

        ObjectNode pod = unscheduledPod("pod-events");
        ArrayNode events = pod.putArray("events");
        Instant base = Instant.parse("2026-12-01T00:00:00Z");
        for (int i = 0; i < 110; i++) {
            events.add(event("ev-" + i, "Normal", "Pulling", "msg-" + i, base.plusSeconds(i).toString(), null));
        }
        for (int i = 0; i < 5; i++) {
            events.add(event("fail-" + i, "Warning", "FailedScheduling", "fail-msg-" + i,
                    "2026-12-05T00:00:0" + i + "Z", null));
        }
        ObjectNode nullTimeEvent = event("fail-null", "Warning", "FailedScheduling", null, null, null);
        nullTimeEvent.putNull("last_timestamp");
        events.add(nullTimeEvent);

        ArrayNode pods = objectMapper.createArrayNode();
        pods.add(pod);
        ((ObjectNode) rsList.get(2)).set("pods", pods);
        stubSnapshot(snapshot);

        Map<String, Object> result = service.getTracking("kubepilot", "web");
        List<Map<String, Object>> sets = listOfMaps(result.get("replica_sets"));
        assertEquals(List.of("rs-new", "rs-mid", "rs-old", "rs-null"),
                sets.stream().map(m -> (String) m.get("name")).toList());

        Map<String, Object> podOut = listOfMaps(sets.get(0).get("pods")).get(0);
        List<Map<String, Object>> eventsOut = listOfMaps(podOut.get("events"));
        assertEquals(100, eventsOut.size());
        for (int i = 0; i < 5; i++) {
            assertEquals("fail-" + (4 - i), eventsOut.get(i).get("uid"));
        }
        assertEquals("ev-109", eventsOut.get(5).get("uid"));
        assertEquals("ev-15", eventsOut.get(99).get("uid"));
        for (Map<String, Object> e : eventsOut) {
            assertEquals(1, e.get("count"));
        }

        List<Map<String, Object>> diagnoses = listOfMaps(podOut.get("diagnoses"));
        assertEquals("failed_scheduling", diagnoses.get(0).get("code"));
        List<String> evidence = stringListValue(diagnoses.get(0).get("evidence"));
        assertEquals(6, evidence.size());
        assertEquals("fail-msg-4", evidence.get(0));
        assertEquals("fail-msg-0", evidence.get(4));
        assertEquals("FailedScheduling", evidence.get(5));
    }

    @Test
    void encodesPathAndPropagatesCollectorExceptions() {
        String expectedPath = "/internal/v1/deployments/team%2Fa%20b/web%2B1/tracking-snapshot";
        when(collectorClient.get(expectedPath)).thenReturn(baseSnapshot());
        Map<String, Object> result = service.getTracking("team/a b", "web+1");
        assertNotNull(result);
        verify(collectorClient).get(eq(expectedPath));

        KubernetesRequestException requestError = new KubernetesRequestException(404, false);
        when(collectorClient.get(eq("/internal/v1/deployments/ns/name/tracking-snapshot"))).thenThrow(requestError);
        KubernetesRequestException thrown = org.junit.jupiter.api.Assertions.assertThrows(
                KubernetesRequestException.class, () -> service.getTracking("ns", "name"));
        assertSame(requestError, thrown);

        when(collectorClient.get(anyString())).thenThrow(new KubernetesUnavailableException());
        org.junit.jupiter.api.Assertions.assertThrows(
                KubernetesUnavailableException.class, () -> service.getTracking("ns2", "name2"));
    }

    private void stubSnapshot(ObjectNode snapshot) {
        when(collectorClient.get(anyString())).thenReturn(snapshot);
    }

    private ObjectNode baseSnapshot() {
        ObjectNode snapshot = objectMapper.createObjectNode();
        ObjectNode dep = snapshot.putObject("deployment");
        dep.put("name", "web").put("namespace", "kubepilot").put("uid", "dep-uid")
                .put("replicas", 1).put("desired_replicas", 1)
                .put("current_replicas", 0).put("ready_replicas", 0).put("available_replicas", 0);
        snapshot.putArray("replica_sets");
        snapshot.putArray("nodes");
        snapshot.putArray("pods_without_replicaset");
        return snapshot;
    }

    private ObjectNode basePod(String name, String uid) {
        ObjectNode pod = objectMapper.createObjectNode();
        pod.put("name", name).put("namespace", "kubepilot").put("uid", uid).put("replica_set_name", "web-1");
        pod.put("phase", "Pending");
        pod.putNull("node_name");
        pod.put("created_at", "2026-12-01T00:00:00Z");
        pod.putNull("start_time");
        pod.putNull("deletion_timestamp");
        pod.putNull("node");
        pod.putNull("scheduled_condition");
        pod.putArray("containers");
        pod.putArray("conditions");
        pod.putArray("events");
        pod.putObject("node_selector");
        pod.putNull("node_affinity_required_terms");
        pod.putArray("tolerations");
        return pod;
    }

    private ObjectNode unscheduledPod(String name) {
        ObjectNode pod = basePod(name, name + "-uid");
        ObjectNode sc = scheduled("False", "Unschedulable", "0/1 nodes are available", "2026-12-01T00:00:00Z");
        pod.set("scheduled_condition", sc);
        ObjectNode cond = pod.putArray("conditions").addObject();
        cond.put("type", "PodScheduled").put("status", "False").put("reason", "Unschedulable")
                .put("message", "0/1 nodes are available").put("last_transition_time", "2026-12-01T00:00:00Z");
        pod.putObject("node_selector").put("disktype", "ssd");
        ObjectNode c = pod.putArray("containers").addObject();
        c.put("name", "app").put("image", "img").putNull("state").put("restart_count", 0).put("ready", false);
        c.putObject("requests").put("cpu", "4");
        return pod;
    }

    private ObjectNode scheduled(String status, String reason, String message, String lastTransition) {
        ObjectNode sc = objectMapper.createObjectNode();
        sc.put("status", status).put("reason", reason).put("message", message).put("last_transition_time", lastTransition);
        return sc;
    }

    private ObjectNode node(String name, boolean ready, boolean schedulable, Map<String, String> labels) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("name", name).put("ready", ready).put("schedulable", schedulable);
        ObjectNode labelsNode = node.putObject("labels");
        labels.forEach(labelsNode::put);
        node.putObject("allocatable");
        node.putArray("taints");
        return node;
    }

    private ObjectNode event(String uid, String type, String reason, String message, String lastTs, Integer count) {
        ObjectNode e = objectMapper.createObjectNode();
        e.put("uid", uid).put("type", type).put("reason", reason);
        if (message == null) {
            e.putNull("message");
        } else {
            e.put("message", message);
        }
        e.put("first_timestamp", lastTs);
        if (lastTs == null) {
            e.putNull("last_timestamp");
        } else {
            e.put("last_timestamp", lastTs);
        }
        if (count != null) {
            e.put("count", count);
        }
        e.putNull("source");
        return e;
    }

    private ObjectNode rs(String name, String uid, String createdAt) {
        ObjectNode rs = objectMapper.createObjectNode();
        rs.put("name", name).put("namespace", "kubepilot").put("uid", uid);
        if (createdAt == null) {
            rs.putNull("created_at");
        } else {
            rs.put("created_at", createdAt);
        }
        rs.putNull("deletion_timestamp");
        rs.put("replicas", 1).put("desired_replicas", 1).put("current_replicas", 1)
                .put("ready_replicas", 1).put("available_replicas", 1);
        rs.putArray("pods");
        return rs;
    }

    private ObjectNode rsWithNoPods(ObjectNode rs) {
        return rs;
    }

    private ArrayNode nodesArray(ObjectNode... nodes) {
        ArrayNode arr = objectMapper.createArrayNode();
        for (ObjectNode node : nodes) {
            arr.add(node);
        }
        return arr;
    }

    private ObjectNode snapshotWithPod(ObjectNode pod, ArrayNode nodes) {
        ObjectNode snapshot = baseSnapshot();
        ArrayNode rsList = snapshot.putArray("replica_sets");
        ObjectNode rs = rs("web-1", "rs-uid-1", "2026-12-01T00:00:00Z");
        rs.putArray("pods").add(pod);
        rsList.add(rs);
        snapshot.set("nodes", nodes);
        return snapshot;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapValue(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOfMaps(Object value) {
        return (List<Map<String, Object>>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringListValue(Object value) {
        return (List<String>) value;
    }

    private static Map<String, Object> firstPod(Map<String, Object> result) {
        List<Map<String, Object>> sets = listOfMaps(result.get("replica_sets"));
        return listOfMaps(sets.get(0).get("pods")).get(0);
    }

    private static List<String> codes(List<Map<String, Object>> diagnoses) {
        List<String> codes = new ArrayList<>();
        for (Map<String, Object> d : diagnoses) {
            codes.add((String) d.get("code"));
        }
        return codes;
    }
}
