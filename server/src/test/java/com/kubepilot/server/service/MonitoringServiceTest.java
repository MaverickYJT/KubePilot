package com.kubepilot.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kubepilot.server.client.CollectorClient;
import com.kubepilot.server.controller.MonitoringController;
import com.kubepilot.server.error.HttpErrorException;
import com.kubepilot.server.error.KubernetesRequestException;
import com.kubepilot.server.error.PrometheusUnavailableException;
import com.kubepilot.server.error.RequestValidationException;
import com.kubepilot.server.integration.PrometheusClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class MonitoringServiceTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private CollectorClient collectorClient;
    private PrometheusClient prometheusClient;
    private MonitoringService service;

    @BeforeEach
    void setUp() {
        collectorClient = mock(CollectorClient.class);
        prometheusClient = mock(PrometheusClient.class);
        service = new MonitoringService(collectorClient, prometheusClient);
    }

    private static JsonNode json(String raw) throws Exception {
        return MAPPER.readTree(raw);
    }

    private static OffsetDateTime utc(long epochSecond) {
        return OffsetDateTime.ofInstant(Instant.ofEpochSecond(epochSecond), ZoneOffset.UTC);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object obj) {
        return (Map<String, Object>) obj;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castList(Object obj) {
        return (List<Map<String, Object>>) obj;
    }

    @Test
    void clusterOverviewSumsQuantitiesAndCountsReadyNodes() throws Exception {
        when(collectorClient.get("/internal/v1/cluster/overview-snapshot")).thenReturn(json("""
                {
                  "nodes": [
                    {"name": "n1", "ready": true, "capacity": {"cpu": "4", "memory": "8Gi"}, "allocatable": {"cpu": "3900m", "memory": "7Gi"}},
                    {"name": "n2", "ready": false, "capacity": {"cpu": "2", "memory": "4Gi"}, "allocatable": {"cpu": "1000m", "memory": "3Gi"}},
                    {"name": "n3", "ready": true, "capacity": {"cpu": "invalid", "memory": "bad"}, "allocatable": {}}
                  ],
                  "pod_count": 5,
                  "running_pod_count": 3,
                  "pending_pod_count": 1
                }
                """));
        when(prometheusClient.query("sum(rate(container_cpu_usage_seconds_total{container!=\"\",container!=\"POD\",image!=\"\"}[5m]))"))
                .thenReturn(List.of(json("{\"metric\":{},\"value\":[1700000000,\"0.25\"]}")));
        when(prometheusClient.query("sum(container_memory_working_set_bytes{container!=\"\",container!=\"POD\",image!=\"\"})"))
                .thenReturn(List.of(json("{\"metric\":{},\"value\":[1700000010,\"1048576\"]}")));

        Map<String, Object> data = service.clusterOverview();
        assertEquals(3, data.get("node_count"));
        assertEquals(2, data.get("ready_node_count"));
        assertEquals(5, data.get("pod_count"));
        assertEquals(3, data.get("running_pod_count"));
        assertEquals(1, data.get("pending_pod_count"));

        Map<String, Object> cpuCapacity = castMap(data.get("cpu_capacity"));
        assertEquals(Set.of("value", "unit", "sample_time"), cpuCapacity.keySet());
        assertEquals(6.0, (Double) cpuCapacity.get("value"), 1e-9);
        assertEquals("cores", cpuCapacity.get("unit"));
        assertNull(cpuCapacity.get("sample_time"));
        assertEquals(4.9, (Double) castMap(data.get("cpu_allocatable")).get("value"), 1e-9);
        assertEquals(12 * Math.pow(1024, 3), (Double) castMap(data.get("memory_capacity")).get("value"), 1e-3);
        assertEquals(10 * Math.pow(1024, 3), (Double) castMap(data.get("memory_allocatable")).get("value"), 1e-3);
        assertEquals(0.25, (Double) castMap(data.get("cpu_usage")).get("value"), 1e-9);
        assertEquals(utc(1700000000), castMap(data.get("cpu_usage")).get("sample_time"));
        assertEquals(1048576.0, (Double) castMap(data.get("memory_usage")).get("value"), 1e-9);
        assertEquals(utc(1700000010), castMap(data.get("memory_usage")).get("sample_time"));
    }

    @Test
    void nodeMonitoringReturnsHistoryAndExpectedPromqlTemplates() throws Exception {
        when(collectorClient.get("/internal/v1/nodes/worker-1/snapshot")).thenReturn(json("""
                {"name": "worker-1", "ready": true, "capacity": {"cpu": "4", "memory": "8Gi"}, "allocatable": {"cpu": "3900m", "memory": "7Gi"}}
                """));
        when(prometheusClient.query(anyString())).thenAnswer(inv -> {
            String q = inv.getArgument(0);
            if (q.contains("container_cpu_usage_seconds_total")) {
                return List.of(json("{\"metric\":{\"node\":\"worker-1\"},\"value\":[1700000000,\"0.25\"]}"));
            }
            return List.of(json("{\"metric\":{\"node\":\"worker-1\"},\"value\":[1700000005,\"1048576\"]}"));
        });
        when(prometheusClient.queryRange(anyString(), any(OffsetDateTime.class), any(OffsetDateTime.class), anyLong()))
                .thenReturn(List.of(json("{\"metric\":{},\"values\":[[1700000000,\"1.5\"],[\"1700000030.5\",\"2.5\"],[\"bad\",\"9\"]]}")));

        Map<String, Object> data = service.nodeMonitoring("worker-1");
        assertEquals("worker-1", data.get("node_name"));
        assertEquals(0.25, (Double) castMap(data.get("cpu_usage")).get("value"), 1e-9);
        assertEquals(3.9, (Double) castMap(data.get("cpu_allocatable")).get("value"), 1e-9);
        List<Map<String, Object>> cpuHistory = castList(data.get("cpu_history"));
        assertEquals(2, cpuHistory.size());
        assertEquals(1.5, (Double) cpuHistory.get(0).get("value"), 1e-9);
        assertEquals(utc(1700000000), cpuHistory.get(0).get("timestamp"));
        assertEquals(OffsetDateTime.ofInstant(Instant.ofEpochSecond(1700000030, 500_000_000), ZoneOffset.UTC),
                cpuHistory.get(1).get("timestamp"));

        ArgumentCaptor<String> instantCaptor = ArgumentCaptor.forClass(String.class);
        verify(prometheusClient, times(2)).query(instantCaptor.capture());
        List<String> instantQueries = instantCaptor.getAllValues();
        assertEquals("sum by (node) (rate(container_cpu_usage_seconds_total{node=\"worker-1\",container!=\"\",container!=\"POD\",image!=\"\"}[5m]))",
                instantQueries.get(0));

        ArgumentCaptor<String> rangeCaptor = ArgumentCaptor.forClass(String.class);
        verify(prometheusClient, times(2)).queryRange(rangeCaptor.capture(), any(OffsetDateTime.class), any(OffsetDateTime.class), anyLong());
        List<String> allQueries = new ArrayList<>();
        allQueries.addAll(instantQueries);
        allQueries.addAll(rangeCaptor.getAllValues());
        for (String q : allQueries) {
            assertTrue(q.contains("container!=\"\""), q);
            assertTrue(q.contains("container!=\"POD\""), q);
            assertTrue(q.contains("image!=\"\""), q);
        }
    }

    @Test
    void nodeMonitoringPropagatesKubernetesNotFoundBeforePrometheus() {
        when(collectorClient.get("/internal/v1/nodes/missing/snapshot"))
                .thenThrow(new KubernetesRequestException(404, false));
        assertThrows(KubernetesRequestException.class, () -> service.nodeMonitoring("missing"));
        verifyNoInteractions(prometheusClient);
    }

    @Test
    void terminatedPodSkipsPrometheusAndReturnsNullUsage() throws Exception {
        when(collectorClient.get("/internal/v1/pods/apps/web-abc/snapshot")).thenReturn(json("""
                {
                  "namespace": "apps",
                  "pod_name": "web-abc",
                  "phase": "Succeeded",
                  "restart_count": 2,
                  "containers": [
                    {"name": "app", "requests": {"cpu": "100m", "memory": "32Mi"}, "limits": {"cpu": "500m", "memory": "64Mi"}}
                  ]
                }
                """));

        Map<String, Object> data = service.podMonitoring("apps", "web-abc");
        assertEquals(true, data.get("terminated"));
        assertEquals("Succeeded", data.get("phase"));
        assertEquals(2, data.get("restart_count"));
        assertNull(castMap(data.get("cpu_usage")).get("value"));
        assertNull(castMap(data.get("memory_usage")).get("value"));
        assertNull(data.get("sample_time"));

        List<Map<String, Object>> containers = castList(data.get("containers"));
        assertEquals(1, containers.size());
        Map<String, Object> app = containers.get(0);
        assertEquals("app", app.get("container_name"));
        assertNull(castMap(app.get("cpu_usage")).get("value"));
        assertEquals(32 * Math.pow(1024, 2), (Double) app.get("memory_requests"), 1e-3);
        assertEquals(0.5, (Double) app.get("cpu_limits"), 1e-9);
        assertEquals(64 * Math.pow(1024, 2), (Double) app.get("memory_limits"), 1e-3);
        verifyNoInteractions(prometheusClient);
    }

    @Test
    void podContainerAggregationDeduplicatesAndAccumulatesByContainer() throws Exception {
        when(collectorClient.get("/internal/v1/pods/apps/web-abc/snapshot")).thenReturn(json("""
                {
                  "namespace": "apps",
                  "pod_name": "web-abc",
                  "phase": "Running",
                  "restart_count": 1,
                  "containers": [
                    {"name": "app", "requests": {}, "limits": {}},
                    {"name": "idle", "requests": {}, "limits": {}}
                  ]
                }
                """));
        when(prometheusClient.query(anyString())).thenAnswer(inv -> {
            String q = inv.getArgument(0);
            assertTrue(q.contains("namespace=\"apps\",pod=\"web-abc\""));
            if (q.contains("container_cpu_usage_seconds_total")) {
                return List.of(
                        json("{\"metric\":{\"container\":\"app\",\"cpu\":\"0\"},\"value\":[1700000000,\"0.1\"]}"),
                        json("{\"metric\":{\"container\":\"app\",\"cpu\":\"1\"},\"value\":[1700000030,\"0.2\"]}"),
                        json("{\"metric\":{\"container\":\"POD\"},\"value\":[1700000030,\"100\"]}"),
                        json("{\"metric\":{\"container\":\"\"},\"value\":[1700000030,\"100\"]}"));
            }
            return List.of(json("{\"metric\":{\"container\":\"app\"},\"value\":[1700000100,\"1048576\"]}"));
        });

        Map<String, Object> data = service.podMonitoring("apps", "web-abc");
        assertEquals(false, data.get("terminated"));
        List<Map<String, Object>> containers = castList(data.get("containers"));
        assertEquals(2, containers.size());

        Map<String, Object> app = containers.get(0);
        assertEquals("app", app.get("container_name"));
        assertEquals(0.3, (Double) castMap(app.get("cpu_usage")).get("value"), 1e-9);
        assertEquals(utc(1700000030), castMap(app.get("cpu_usage")).get("sample_time"));
        assertEquals(1048576.0, (Double) castMap(app.get("memory_usage")).get("value"), 1e-9);
        assertEquals(utc(1700000100), castMap(app.get("memory_usage")).get("sample_time"));

        // 无数据容器保留 null usage
        Map<String, Object> idle = containers.get(1);
        assertEquals("idle", idle.get("container_name"));
        assertNull(castMap(idle.get("cpu_usage")).get("value"));

        // Python 第 176-180 行行为：外层 cpu/memory sample_time 共享同一个 max(sample_times)
        assertEquals(0.3, (Double) castMap(data.get("cpu_usage")).get("value"), 1e-9);
        assertEquals(utc(1700000100), castMap(data.get("cpu_usage")).get("sample_time"));
        assertEquals(utc(1700000100), castMap(data.get("memory_usage")).get("sample_time"));
        assertEquals(utc(1700000100), data.get("sample_time"));
    }

    @Test
    void deploymentMonitoringAggregatesOwnedPodsAndBuildsRegexMatcher() throws Exception {
        when(collectorClient.get("/internal/v1/deployments/apps/web/tracking-snapshot")).thenReturn(json("""
                {
                  "deployment": {"replicas": 2, "desired_replicas": 2, "current_replicas": 2, "ready_replicas": 1, "available_replicas": 1},
                  "replica_sets": [
                    {"uid": "rs1", "pods": [
                      {"uid": "p2", "name": "web-def", "namespace": "apps", "phase": "Running"},
                      {"uid": "p1", "name": "web-abc", "namespace": "apps", "phase": ""}
                    ]},
                    {"uid": "rs2", "pods": [
                      {"uid": "p1", "name": "web-abc", "namespace": "apps", "phase": "Running"},
                      {"uid": "p3", "name": "web-123", "namespace": "apps", "phase": "Pending"}
                    ]}
                  ]
                }
                """));
        when(prometheusClient.query(anyString())).thenAnswer(inv -> {
            String q = inv.getArgument(0);
            if (q.contains("container_cpu_usage_seconds_total")) {
                return List.of(
                        json("{\"metric\":{\"pod\":\"web-abc\",\"container\":\"app\"},\"value\":[1700000000,\"0.1\"]}"),
                        json("{\"metric\":{\"pod\":\"web-abc\",\"container\":\"sidecar\"},\"value\":[1700000030,\"0.2\"]}"),
                        json("{\"metric\":{\"pod\":\"web-def\"},\"value\":[1700000010,\"0.5\"]}"),
                        json("{\"metric\":{\"pod\":\"\"},\"value\":[1700000099,\"100\"]}"));
            }
            return List.of(json("{\"metric\":{\"pod\":\"web-abc\"},\"value\":[1700000005,\"1048576\"]}"));
        });
        when(prometheusClient.queryRange(anyString(), any(OffsetDateTime.class), any(OffsetDateTime.class), anyLong()))
                .thenReturn(List.of(json("{\"metric\":{},\"values\":[[1700000000,\"1.5\"]]}")));

        Map<String, Object> data = service.deploymentMonitoring("apps", "web");
        assertEquals(2, data.get("desired_replicas"));
        assertEquals(2, data.get("current_replicas"));
        assertEquals(1, data.get("ready_replicas"));
        assertEquals(1, data.get("available_replicas"));

        List<Map<String, Object>> pods = castList(data.get("pods"));
        assertEquals(3, pods.size());
        assertEquals("web-def", pods.get(0).get("pod_name"));
        assertEquals("web-abc", pods.get(1).get("pod_name"));
        assertEquals("web-123", pods.get(2).get("pod_name"));
        assertEquals("Running", pods.get(0).get("phase"));
        assertEquals("Unknown", pods.get(1).get("phase"));
        assertEquals(0.3, (Double) castMap(pods.get(1).get("cpu_usage")).get("value"), 1e-9);
        assertEquals(1048576.0, (Double) castMap(pods.get(1).get("memory_usage")).get("value"), 1e-9);
        assertNull(castMap(pods.get(2).get("cpu_usage")).get("value"));

        assertEquals(0.8, (Double) castMap(data.get("cpu_usage")).get("value"), 1e-9);
        assertEquals(utc(1700000030), castMap(data.get("cpu_usage")).get("sample_time"));
        assertEquals(utc(1700000005), castMap(data.get("memory_usage")).get("sample_time"));
        assertEquals(1, castList(data.get("cpu_history")).size());
        assertEquals(1, castList(data.get("memory_history")).size());

        ArgumentCaptor<String> instantCaptor = ArgumentCaptor.forClass(String.class);
        verify(prometheusClient, times(2)).query(instantCaptor.capture());
        for (String q : instantCaptor.getAllValues()) {
            assertTrue(q.contains("pod=~\"^(?:web-123|web-abc|web-def)$\""), q);
            assertTrue(q.startsWith("sum by (pod) ("), q);
            assertTrue(q.contains("namespace=\"apps\""), q);
        }
        ArgumentCaptor<String> rangeCaptor = ArgumentCaptor.forClass(String.class);
        verify(prometheusClient, times(2)).queryRange(rangeCaptor.capture(), any(OffsetDateTime.class), any(OffsetDateTime.class), anyLong());
        for (String q : rangeCaptor.getAllValues()) {
            assertTrue(q.contains("pod=~\"^(?:web-123|web-abc|web-def)$\""), q);
        }
    }

    @Test
    void deploymentMonitoringWithNoOwnedPodsSkipsPrometheus() throws Exception {
        when(collectorClient.get("/internal/v1/deployments/apps/empty/tracking-snapshot")).thenReturn(json("""
                {
                  "deployment": {"replicas": 0, "desired_replicas": 0, "current_replicas": 0, "ready_replicas": 0, "available_replicas": 0},
                  "replica_sets": []
                }
                """));
        Map<String, Object> data = service.deploymentMonitoring("apps", "empty");
        assertEquals(0, data.get("desired_replicas"));
        assertEquals(List.of(), data.get("pods"));
        assertEquals(List.of(), data.get("cpu_history"));
        assertEquals(List.of(), data.get("memory_history"));
        assertNull(castMap(data.get("cpu_usage")).get("value"));
        verifyNoInteractions(prometheusClient);
    }

    @Test
    void queryHistoryRejectsUnsupportedMetricAndBadTimeRangesWithHttpError() {
        OffsetDateTime end = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(5);
        OffsetDateTime start = end.minusHours(1);

        assertHttpError(422, "Unsupported metric type", () ->
                service.queryHistory("arbitrary", start, end, 30, null, null, null, null));
        assertHttpError(422, "start and end must be timezone-aware and ordered", () ->
                service.queryHistory("node_cpu", null, end, 30, null, null, null, null));
        assertHttpError(422, "start and end must be timezone-aware and ordered", () ->
                service.queryHistory("node_cpu", start, null, 30, null, null, null, null));
        assertHttpError(422, "start and end must be timezone-aware and ordered", () ->
                service.queryHistory("node_cpu", end, start, 30, null, null, null, null));
        assertHttpError(422, "start and end must be timezone-aware and ordered", () ->
                service.queryHistory("node_cpu", start, start, 30, null, null, null, null));

        OffsetDateTime futureEnd = OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(5);
        assertHttpError(422, "end cannot be in the future", () ->
                service.queryHistory("node_cpu", futureEnd.minusHours(1), futureEnd, 30, null, null, null, null));

        assertHttpError(422, "Time range or sample count exceeds the allowed limit", () ->
                service.queryHistory("node_cpu", end.minusDays(8), end, 30, null, null, null, null));
        assertHttpError(422, "Time range or sample count exceeds the allowed limit", () ->
                service.queryHistory("node_cpu", end.minusSeconds(10), end, 30, null, null, null, null));
        // duration = 300000s (<7d)，step=30 时样本数为 10001 > 10000
        assertHttpError(422, "Time range or sample count exceeds the allowed limit", () ->
                service.queryHistory("node_cpu", end.minusSeconds(300000), end, 30, null, null, null, null));

        // step=31 时样本数不超过 10000，允许通过
        when(prometheusClient.queryRange(anyString(), any(OffsetDateTime.class), any(OffsetDateTime.class), anyLong()))
                .thenReturn(List.of());
        Map<String, Object> ok = service.queryHistory("node_cpu", end.minusSeconds(300000), end, 31, null, null, null, null);
        assertEquals(31L, ok.get("step_seconds"));
        verifyNoInteractions(collectorClient);
    }

    @Test
    void queryHistoryEnforcesFilterCombinationsAndEscapesLabels() throws Exception {
        OffsetDateTime end = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(5);
        OffsetDateTime start = end.minusHours(1);

        assertHttpError(422, "This metric only accepts the node filter", () ->
                service.queryHistory("node_cpu", start, end, 30, "apps", null, null, null));
        assertHttpError(422, "This metric only accepts the node filter", () ->
                service.queryHistory("node_memory", start, end, 30, null, null, "web", null));
        assertHttpError(422, "This metric only accepts the node filter", () ->
                service.queryHistory("node_cpu", start, end, 30, null, null, null, "web"));

        assertHttpError(422, "Pod metrics require namespace and pod only", () ->
                service.queryHistory("pod_cpu", start, end, 30, null, null, "web", null));
        assertHttpError(422, "Pod metrics require namespace and pod only", () ->
                service.queryHistory("pod_memory", start, end, 30, "apps", null, null, null));
        assertHttpError(422, "Pod metrics require namespace and pod only", () ->
                service.queryHistory("pod_cpu", start, end, 30, "apps", "n1", "web", null));

        assertHttpError(422, "Deployment metrics require namespace and deployment only", () ->
                service.queryHistory("deployment_cpu", start, end, 30, "apps", null, null, null));
        assertHttpError(422, "Deployment metrics require namespace and deployment only", () ->
                service.queryHistory("deployment_memory", start, end, 30, "apps", "n1", null, "web"));

        when(prometheusClient.queryRange(anyString(), any(OffsetDateTime.class), any(OffsetDateTime.class), anyLong()))
                .thenReturn(List.of(json("{\"values\":[[1700000000,\"1\"]]}")));

        Map<String, Object> nodeResult = service.queryHistory("node_cpu", start, end, 30, null, "x\"} or vector(1)", null, null);
        assertEquals("node_cpu", nodeResult.get("metric"));
        assertEquals("cores", nodeResult.get("unit"));
        assertEquals(start, nodeResult.get("start"));
        assertEquals(end, nodeResult.get("end"));
        assertEquals(30L, nodeResult.get("step_seconds"));

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(prometheusClient).queryRange(captor.capture(), any(OffsetDateTime.class), any(OffsetDateTime.class), anyLong());
        String nodePromql = captor.getValue();
        assertTrue(nodePromql.contains("node=\"x\\\"} or vector(1)\""), nodePromql);
        assertEquals(1, nodePromql.chars().filter(c -> c == '{').count());
        verify(prometheusClient, never()).query(anyString());

        service.queryHistory("pod_cpu", start, end, 60, "apps", null, "web-1", null);
        ArgumentCaptor<String> podCaptor = ArgumentCaptor.forClass(String.class);
        verify(prometheusClient, times(2)).queryRange(podCaptor.capture(), any(OffsetDateTime.class), any(OffsetDateTime.class), anyLong());
        String podPromql = podCaptor.getAllValues().get(1);
        assertTrue(podPromql.startsWith("sum by (pod) ("), podPromql);
        assertTrue(podPromql.contains("namespace=\"apps\",pod=\"web-1\""), podPromql);
    }

    @Test
    void queryHistoryDeploymentBranchUsesOwnedPodsAndEmptyOwnedPodsReturn404() throws Exception {
        OffsetDateTime end = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(5);
        OffsetDateTime start = end.minusHours(1);

        when(collectorClient.get("/internal/v1/deployments/apps/empty/tracking-snapshot"))
                .thenReturn(json("{\"deployment\":{},\"replica_sets\":[]}"));
        HttpErrorException emptyEx = assertThrows(HttpErrorException.class, () ->
                service.queryHistory("deployment_cpu", start, end, 30, "apps", null, null, "empty"));
        assertEquals(404, emptyEx.getStatus());
        assertEquals("http_error", emptyEx.getCode());
        assertEquals("Deployment has no current owned Pods", emptyEx.getMessage());
        verifyNoInteractions(prometheusClient);

        when(collectorClient.get("/internal/v1/deployments/apps/web/tracking-snapshot"))
                .thenReturn(json("""
                        {"deployment":{}, "replica_sets": [{"uid": "rs1", "pods": [{"uid": "u1", "name": "web-abc"}]}]}
                        """));
        when(prometheusClient.queryRange(anyString(), any(OffsetDateTime.class), any(OffsetDateTime.class), anyLong()))
                .thenReturn(List.of(json("{\"values\":[[1700000000,\"1\"]]}")));
        Map<String, Object> result = service.queryHistory("deployment_cpu", start, end, 30, "apps", null, null, "web");
        assertEquals("cores", result.get("unit"));
        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(prometheusClient).queryRange(captor.capture(), any(OffsetDateTime.class), any(OffsetDateTime.class), anyLong());
        assertEquals("sum by (pod) (rate(container_cpu_usage_seconds_total{namespace=\"apps\",pod=~\"^(?:web-abc)$\",container!=\"\",container!=\"POD\",image!=\"\"}[5m]))",
                captor.getValue());

        // 只有 node 指标接受 namespace 时也可能非法：deployment 缺失 deployment 返回 422 而非 404
        assertHttpError(422, "Deployment metrics require namespace and deployment only", () ->
                service.queryHistory("deployment_cpu", start, end, 30, "apps", null, null, null));
    }

    @Test
    void queryHistoryAggregatesMatrixSkipsBadPointsAndCapsAt10000Samples() throws Exception {
        OffsetDateTime end = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(5);
        OffsetDateTime start = end.minusHours(1);

        when(prometheusClient.queryRange(anyString(), any(OffsetDateTime.class), any(OffsetDateTime.class), anyLong()))
                .thenReturn(List.of(
                        json("{\"values\":[[1700000000,\"2\"],[1700000030,\"3\"],[\"bad\",\"1\"],[1700000030,\"oops\"]]}"),
                        json("{\"values\":[[1700000000,\"4\"],\"bad\"]}")));
        Map<String, Object> result = service.queryHistory("node_memory", start, end, 30, null, "n1", null, null);
        assertEquals("bytes", result.get("unit"));
        List<Map<String, Object>> samples = castList(result.get("samples"));
        assertEquals(2, samples.size());
        assertEquals(6.0, (Double) samples.get(0).get("value"), 1e-9);
        assertEquals(utc(1700000000), samples.get(0).get("timestamp"));
        assertEquals(3.0, (Double) samples.get(1).get("value"), 1e-9);
        assertEquals(utc(1700000030), samples.get(1).get("timestamp"));

        StringBuilder values = new StringBuilder("[");
        for (int i = 0; i < 10005; i++) {
            if (i > 0) {
                values.append(',');
            }
            values.append('[').append(1700000000L + i).append(",\"1\"]");
        }
        values.append(']');
        when(prometheusClient.queryRange(anyString(), any(OffsetDateTime.class), any(OffsetDateTime.class), anyLong()))
                .thenReturn(List.of(json("{\"metric\":{},\"values\":" + values + "}")));
        Map<String, Object> capped = service.queryHistory("node_cpu", start, end, 30, null, null, null, null);
        assertEquals(10000, castList(capped.get("samples")).size());
    }

    @Test
    void selectorAndLabelEscapingMatchesPythonJsonDumps() {
        assertEquals("namespace=\"team\\\"\\\\prod\",pod=\"web-1\"",
                MonitoringService.selector("namespace", "team\"\\prod", "pod", "web-1"));
        String expr = MonitoringService.cpuExpr(MonitoringService.selector("node", "node\"\n"));
        assertEquals("sum by (node) (rate(container_cpu_usage_seconds_total{node=\"node\\\"\\n\",container!=\"\",container!=\"POD\",image!=\"\"}[5m]))",
                expr);
        assertTrue(expr.contains("container!=\"\""));
        assertEquals("\"\\u4e2d\\u6587\\u0000\\u007f\\b\\f\\u000b\\ud83d\\ude00\"",
                MonitoringService.jsonQuote("中文\u0000\u007f\b\f\u000b\uD83D\uDE00"));
        assertEquals("namespace=\"apps\",pod=~\"^(?:web-abc)$\"",
                MonitoringService.podMatcher("apps", List.of("web-abc")));
        assertEquals("namespace=\"apps\",pod=~\"^(?:a\\\\.b-1|c\\\\+d)$\"",
                MonitoringService.podMatcher("apps", List.of("a.b-1", "c+d")));
    }

    @Test
    void controllerValidatesStepLengthsAndDatetimeFormatsAndWrapsEnvelope() {
        MonitoringService mockService = mock(MonitoringService.class);
        MonitoringController controller = new MonitoringController(mockService);
        String start = OffsetDateTime.now(ZoneOffset.UTC).minusHours(1).toString();
        String end = OffsetDateTime.now(ZoneOffset.UTC).toString();

        assertThrows(RequestValidationException.class, () ->
                controller.query("node_cpu", start, end, "1", null, null, null, null));
        assertThrows(RequestValidationException.class, () ->
                controller.query("node_cpu", start, end, "3601", null, null, null, null));
        assertThrows(RequestValidationException.class, () ->
                controller.query("node_cpu", start, end, "abc", null, null, null, null));
        assertThrows(RequestValidationException.class, () ->
                controller.query("node_cpu", start, end, "30", "", null, null, null));
        assertThrows(RequestValidationException.class, () ->
                controller.query("node_cpu", start, end, "30", "a".repeat(64), null, null, null));
        assertThrows(RequestValidationException.class, () ->
                controller.query("node_cpu", start, end, "30", null, "n".repeat(254), null, null));
        assertThrows(RequestValidationException.class, () ->
                controller.query("node_cpu", "not-a-date", end, "30", null, null, null, null));

        // 无时区 ISO 字符串可解析，但 service 会按无时区规则拒绝；这里 mock service 验证传入 null 表示无时区
        when(mockService.queryHistory(anyString(), any(), any(), anyLong(), any(), any(), any(), any()))
                .thenReturn(Map.of("ok", true));
        var response = controller.query("node_cpu", "2026-12-28T10:00:00", "2026-12-28T11:00:00Z", "30", null, null, null, null);
        assertEquals("success", response.code());
        assertEquals("Success", response.message());
        assertEquals(Map.of("ok", true), response.data());
        assertNull(response.error());
        verify(mockService).queryHistory("node_cpu", null, OffsetDateTime.parse("2026-12-28T11:00:00Z"), 30L, null, null, null, null);

        // service 抛出的异常不被 controller 捕获
        when(prometheusClient.queryRange(anyString(), any(OffsetDateTime.class), any(OffsetDateTime.class), anyLong()))
                .thenThrow(new PrometheusUnavailableException());
        assertThrows(PrometheusUnavailableException.class, () -> service.queryHistory(
                "node_cpu", OffsetDateTime.now(ZoneOffset.UTC).minusHours(1), OffsetDateTime.now(ZoneOffset.UTC), 30,
                null, null, null, null));
    }

    private static void assertHttpError(int expectedStatus, String expectedMessage, Runnable action) {
        HttpErrorException ex = assertThrows(HttpErrorException.class, action::run);
        assertEquals(expectedStatus, ex.getStatus());
        assertEquals("http_error", ex.getCode());
        assertEquals(expectedMessage, ex.getMessage());
        assertInstanceOf(String.class, ex.getCode());
        assertNotNull(ex.getMessage());
        assertFalse(ex.getMessage().isBlank());
    }
}
