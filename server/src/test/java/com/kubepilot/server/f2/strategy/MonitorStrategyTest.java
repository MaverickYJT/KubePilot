package com.kubepilot.server.f2.strategy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kubepilot.server.client.CollectorClient;
import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.integration.PrometheusClient;
import com.kubepilot.server.observability.FeatureAudit;
import com.kubepilot.server.observability.FeatureJson;
import com.kubepilot.server.observability.ObservabilityProperties;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MonitorStrategyTest {
    private static final AtomicLong DB_SEQ = new AtomicLong();

    private JdbcTemplate jdbc;
    private StrategyRepository repo;
    private StrategyTemplateService templateService;
    private StrategyMappingService mappingService;
    private PodMonitorRenderer renderer;
    private StrategyBindingService bindingService;
    private PodMetricQueryService metricQueryService;
    private CollectorClient collector;
    private PrometheusClient prom;
    private ObjectMapper om;

    private final AtomicReference<List<Map<String, Object>>> podsRef = new AtomicReference<>(new ArrayList<>());
    private final Map<String, Map<String, Object>> liveMonitors = new LinkedHashMap<>();
    private final List<String> deletedMonitorRefs = new ArrayList<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:strat_" + DB_SEQ.incrementAndGet() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=false");
        ds.setUser("sa");
        new ResourceDatabasePopulator(new ClassPathResource("observability-schema.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        om = new ObjectMapper();

        repo = new StrategyRepository(jdbc);
        FeatureAudit audit = mock(FeatureAudit.class);
        templateService = new StrategyTemplateService(repo, jdbc, audit);
        mappingService = new StrategyMappingService(repo, audit);
        templateService.seedBuiltinTemplates();
        mappingService.seedBuiltinMappings();

        ObservabilityProperties props = new ObservabilityProperties();
        props.setMonitoringNamespace("monitoring");
        props.setReconcileEnabled(false);
        renderer = new PodMonitorRenderer(props);
        collector = mock(CollectorClient.class);
        prom = mock(PrometheusClient.class);

        when(collector.get(eq("/internal/v1/observability/discovery/pods"), anyMap())).thenAnswer(inv ->
                om.valueToTree(Map.of("items", podsRef.get())));
        when(collector.get(eq("/internal/v1/observability/resources"), anyMap())).thenAnswer(inv ->
                om.valueToTree(Map.of("items", new ArrayList<>(liveMonitors.values()))));
        when(collector.post(eq("/internal/v1/observability/resources/apply"), any())).thenAnswer(inv -> {
            Map<String, Object> body = inv.getArgument(1);
            for (Object o : (List<?>) body.get("resources")) {
                Map<String, Object> obj = (Map<String, Object>) o;
                Map<String, Object> meta = (Map<String, Object>) obj.get("metadata");
                String key = meta.get("namespace") + "/" + meta.get("name");
                liveMonitors.put(key, om.readValue(om.writeValueAsString(obj), Map.class));
            }
            return om.readTree("{\"applied_count\":1,\"unchanged_count\":0}");
        });
        when(collector.post(eq("/internal/v1/observability/resources/delete"), any())).thenAnswer(inv -> {
            Map<String, Object> body = inv.getArgument(1);
            for (Object o : (List<?>) body.get("items")) {
                Map<String, Object> ref = (Map<String, Object>) o;
                String key = ref.get("namespace") + "/" + ref.get("name");
                liveMonitors.remove(key);
                deletedMonitorRefs.add(key);
            }
            return om.readTree("{\"deleted_count\":1}");
        });

        bindingService = new StrategyBindingService(repo, templateService, mappingService, renderer, collector, props, audit);
        metricQueryService = new PodMetricQueryService(repo, prom);
    }

    @Test
    void templateVersioningAndMappingSelection() {
        Map<String, Object> draft = templateService.createTemplate(Map.of(
                "template_key", "custom-java-metrics",
                "name", "Custom Java",
                "component_type", "JAVA",
                "scrape_config", Map.of("interval", "15s"),
                "metric_definitions", List.of(Map.of(
                        "code", "custom_up", "title", "Up", "unit", "count",
                        "promql_template", "up{selector}"))));
        long id = ((Number) draft.get("id")).longValue();
        assertEquals("DRAFT", draft.get("status"));

        Map<String, Object> pub = templateService.publishTemplate(id);
        assertEquals("PUBLISHED", pub.get("status"));
        FeatureException ex = assertThrows(FeatureException.class, () -> templateService.updateTemplate(id, Map.of("name", "x")));
        assertEquals(409, ex.getStatus());

        Map<String, Object> draft2 = templateService.createDraft(id, Map.of("name", "Custom Java v2"));
        assertEquals(2, ((Number) draft2.get("version")).intValue());

        Map<String, Object> exported = templateService.exportTemplate(id);
        Map<String, Object> imported = templateService.importTemplate(exported);
        assertEquals("DRAFT", imported.get("status"));
        assertEquals(3, ((Number) imported.get("version")).intValue());

        Map<String, Object> mapping = mappingService.selectMappingForProfile(Map.of("app_type", "JAVA", "framework", "spring-boot"));
        assertNotNull(mapping);
        assertNull(mappingService.selectMappingForProfile(Map.of("app_type", "UNKNOWN")));
    }

    @Test
    void rendererProducesManagedPodMonitorWithKeepRelabeling() {
        Map<String, Object> template = firstTemplate("jvm-standard");
        Map<String, Object> profile = Map.of(
                "namespace", "prod", "pod_name", "order-1", "pod_uid", "uid-1111-2222", "app_type", "JAVA",
                "management_port", 8080, "metrics_path", "/actuator/prometheus", "protocol", "http",
                "labels", Map.of("app", "order", "app.kubernetes.io/name", "order"));
        Map<String, Object> rendered = renderer.render(profile, template, Map.of("interval", "20s"), Map.of());
        Map<String, Object> obj = FeatureJson.asMap(rendered.get("object"));
        assertEquals("PodMonitor", obj.get("kind"));
        Map<String, Object> meta = FeatureJson.asMap(obj.get("metadata"));
        assertEquals("monitoring", meta.get("namespace"));
        Map<String, Object> labels = FeatureJson.asMap(meta.get("labels"));
        assertEquals("kubepilot", labels.get("app.kubernetes.io/managed-by"));
        assertEquals("uid-1111-2222", labels.get("kubepilot.io/pod-uid"));

        Map<String, Object> spec = FeatureJson.asMap(obj.get("spec"));
        List<Map<String, Object>> eps = new ArrayList<>();
        for (Object o : (List<?>) spec.get("podMetricsEndpoints")) {
            eps.add(FeatureJson.asMap(o));
        }
        assertEquals(1, eps.size());
        assertEquals("/actuator/prometheus", eps.get(0).get("path"));
        List<?> relabel = (List<?>) eps.get(0).get("relabelings");
        Map<String, Object> keep = FeatureJson.asMap(relabel.get(0));
        assertEquals("keep", keep.get("action"));
        assertEquals("order-1", keep.get("regex"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void bindingReconcilePinningUpgradeDriftOrphanAndSafety() {
        String profileId = seedProfile("uid-1", "svc-1", "prod", "JAVA");
        podsRef.set(new ArrayList<>(List.of(livePod("uid-1", "svc-1", "prod"))));

        Map<String, Object> r1 = bindingService.reconcile(Map.of());
        assertEquals(1, r1.get("created"), String.valueOf(r1));
        assertEquals(1, liveMonitors.size());
        assertEquals(0, r1.get("failed"));

        List<Map<String, Object>> bindings = repo.queryBindingRows(Map.of("namespace", "prod"));
        assertEquals(1, bindings.size());
        Map<String, Object> b1 = bindings.get(0);
        assertEquals("SYNCED", b1.get("status"));
        int v1 = ((Number) b1.get("strategy_version")).intValue();
        String renderedV1 = (String) b1.get("rendered_spec_json");

        Map<String, Object> r2 = bindingService.reconcile(Map.of());
        assertEquals(0, r2.get("created"));
        assertEquals(1, r2.get("unchanged"), String.valueOf(r2));

        // Publish a new version of the bound template -> reconcile must NOT change existing binding spec/version.
        Map<String, Object> publishedV1 = repo.toTemplateMap(repo.templateRowById(((Number) b1.get("strategy_template_id")).longValue()));
        Map<String, Object> draft2 = templateService.createDraft(((Number) publishedV1.get("id")).longValue(), Map.of("name", "v2 template"));
        templateService.publishTemplate(((Number) draft2.get("id")).longValue());

        Map<String, Object> r3 = bindingService.reconcile(Map.of());
        assertEquals(0, r3.get("created"));
        Map<String, Object> afterPinned = repo.bindingRowById(((Number) b1.get("id")).longValue());
        assertEquals(v1, ((Number) afterPinned.get("strategy_version")).intValue());
        assertEquals(renderedV1, afterPinned.get("rendered_spec_json"));

        // Explicit upgrade applies the new version.
        Map<String, Object> up = bindingService.upgradeBindings(Map.of("strategy_template_id", draft2.get("id")));
        assertEquals(1, up.get("upgraded"), String.valueOf(up));
        assertEquals(0, up.get("failed"));
        Map<String, Object> afterUp = repo.bindingRowById(((Number) b1.get("id")).longValue());
        assertEquals(2, ((Number) afterUp.get("strategy_version")).intValue());

        // Manual drift in live monitor spec -> reconcile repairs it.
        String monKey = afterUp.get("monitor_namespace") + "/" + afterUp.get("monitor_name");
        Map<String, Object> drifted = new LinkedHashMap<>(liveMonitors.get(monKey));
        Map<String, Object> spec = new LinkedHashMap<>(FeatureJson.asMap(drifted.get("spec")));
        spec.put("interval", "999s");
        drifted.put("spec", spec);
        liveMonitors.put(monKey, drifted);

        Map<String, Object> rDrift = bindingService.reconcile(Map.of());
        assertTrue(((Number) rDrift.get("updated")).intValue() >= 1, String.valueOf(rDrift));
        assertEquals(renderedV1Equals(afterUp), liveMonitors.get(monKey).get("spec"));

        // Collector read failure -> reconcile must NEVER delete bindings or monitors.
        deletedMonitorRefs.clear();
        when(collector.get(eq("/internal/v1/observability/discovery/pods"), anyMap()))
                .thenThrow(new RuntimeException("collector unreachable"));
        Map<String, Object> rUnsafe = bindingService.reconcile(Map.of());
        assertEquals(0, rUnsafe.get("deleted"));
        assertTrue(deletedMonitorRefs.isEmpty());
        assertEquals(1, liveMonitors.size());

        // Pod disappears and collector healthy -> auto cleanup unbinds and deletes monitor.
        when(collector.get(eq("/internal/v1/observability/discovery/pods"), anyMap())).thenAnswer(inv ->
                om.valueToTree(Map.of("items", List.of())));
        podsRef.set(List.of());
        Map<String, Object> rGone = bindingService.reconcile(Map.of());
        assertEquals(1, rGone.get("deleted"), String.valueOf(rGone));
        assertTrue(liveMonitors.isEmpty());
        Map<String, Object> afterGone = repo.bindingRowById(((Number) b1.get("id")).longValue());
        assertEquals("UNBOUND", afterGone.get("status"));
        assertNotNull(profileId);
    }

    @Test
    void podMetricQueryInstantRangeFallbackAndValidation() throws Exception {
        seedProfile("uid-q", "svc-q", "prod", "JAVA");
        String jsonInstant = "{\"metric\":{\"__name__\":\"jvm_memory_used_bytes\",\"pod\":\"svc-q\",\"namespace\":\"prod\"},\"value\":[1700000000,\"123.5\"]}";
        String jsonOtherPod = "{\"metric\":{\"__name__\":\"jvm_memory_used_bytes\",\"pod\":\"other-pod\",\"namespace\":\"prod\"},\"value\":[1700000000,\"999\"]}";

        when(prom.query(anyString())).thenReturn(List.of(om.readTree(jsonInstant), om.readTree(jsonOtherPod)));
        Map<String, Object> res = metricQueryService.query(Map.of(
                "namespace", "prod", "pod_name", "svc-q", "metric_code", "jvm_memory_used_bytes"));
        List<?> series = (List<?>) res.get("series");
        assertEquals(1, series.size());
        ArgumentCaptor<String> promqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(prom, atLeastOnce()).query(promqlCaptor.capture());
        assertTrue(promqlCaptor.getAllValues().stream()
                        .anyMatch(q -> q.contains("jvm_memory_used_bytes{namespace=\"prod\",pod=\"svc-q\"}")),
                String.valueOf(promqlCaptor.getAllValues()));
        Map<String, Object> s0 = FeatureJson.asMap(series.get(0));
        List<?> samples = (List<?>) s0.get("samples");
        assertEquals(1, samples.size());
        assertEquals(123.5, ((Number) FeatureJson.asMap(samples.get(0)).get("value")).doubleValue(), 0.001);

        String rangeCode = firstRangeCode();
        String jsonRange = "{\"metric\":{\"pod\":\"svc-q\",\"namespace\":\"prod\"},\"values\":[[1700000000,\"10\"],[1700000030,\"20\"]]}";
        when(prom.queryRange(anyString(), any(OffsetDateTime.class), any(OffsetDateTime.class), anyLong()))
                .thenReturn(List.of(om.readTree(jsonRange)));
        Map<String, Object> rRange = metricQueryService.query(Map.of(
                "namespace", "prod", "pod_name", "svc-q", "metric_code", rangeCode, "range", "1h"));
        assertEquals(1, ((List<?>) rRange.get("series")).size());

        assertThrows(FeatureException.class, () -> metricQueryService.query(Map.of(
                "namespace", "prod", "pod_name", "svc-q", "metric_code", rangeCode, "range", "bad")));
        assertThrows(FeatureException.class, () -> metricQueryService.query(Map.of(
                "pod_name", "svc-q", "metric_code", rangeCode)));
        FeatureException nf = assertThrows(FeatureException.class, () -> metricQueryService.query(Map.of(
                "namespace", "prod", "pod_name", "svc-q", "metric_code", "no_such_metric_xyz")));
        assertEquals("metric_not_found", nf.getCode());
    }

    private String firstRangeCode() {
        Map<String, Object> t = firstTemplate("jvm-standard");
        List<?> defs = (List<?>) t.get("metric_definitions");
        return FeatureJson.string(FeatureJson.asMap(defs.get(0)).get("code"), "jvm_memory_used_bytes");
    }

    private Map<String, Object> firstTemplate(String key) {
        return templateService.getTemplate(((Number) repo.latestPublishedByKey(key).get("id")).longValue());
    }

    private Object renderedV1Equals(Map<String, Object> bindingRow) {
        return FeatureJson.map(FeatureJson.string(bindingRow.get("rendered_spec_json"), "{}")).get("spec");
    }

    private String seedProfile(String uid, String podName, String ns, String appType) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("pod_uid", uid);
        p.put("namespace", ns);
        p.put("pod_name", podName);
        p.put("workload_kind", "Deployment");
        p.put("workload_name", podName);
        p.put("app_type", appType);
        p.put("component_type", "java");
        p.put("framework", "spring-boot");
        p.put("version", "3.2");
        p.put("management_port", 8080);
        p.put("metrics_path", "/actuator/prometheus");
        p.put("protocol", "http");
        p.put("ports", List.of(8080));
        p.put("labels", Map.of("app", podName));
        p.put("discovery_status", "DISCOVERED");
        new com.kubepilot.server.f2.discovery.DiscoveryProfileStore(jdbc,
                new com.kubepilot.server.f2.discovery.DiscoveryRepository(jdbc)).upsertProfile(p);
        return String.valueOf(jdbc.queryForObject("SELECT id FROM service_profiles WHERE pod_uid=?", Long.class, uid));
    }

    private Map<String, Object> livePod(String uid, String name, String ns) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("uid", uid);
        p.put("name", name);
        p.put("namespace", ns);
        p.put("labels", Map.of("app", name));
        p.put("containers", List.of(Map.of("name", "app", "image", "java:17", "ports", List.of(Map.of("container_port", 8080)))));
        return p;
    }

    @SuppressWarnings("unused")
    private static List<JsonNode> emptyJsonList() {
        return List.of();
    }
}
