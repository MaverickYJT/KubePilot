package com.kubepilot.server.f1;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kubepilot.server.client.CollectorClient;
import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.integration.PrometheusClient;
import com.kubepilot.server.observability.FeatureAudit;
import com.kubepilot.server.observability.ObservabilityProperties;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class F1GovernanceTest {
    private static final AtomicLong DB_SEQ = new AtomicLong();

    private JdbcTemplate jdbc;
    private MetricCodeCatalog catalog;
    private MappingService mappingService;
    private TemplateService templateService;
    private BindingService bindingService;
    private CollectorClient collector;
    private PrometheusClient prom;

    @BeforeEach
    void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:f1gov_" + DB_SEQ.incrementAndGet() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=false");
        ds.setUser("sa");
        new ResourceDatabasePopulator(new ClassPathResource("observability-schema.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);

        ObservabilityProperties props = new ObservabilityProperties();
        props.setMonitoringNamespace("monitoring");
        props.setClusterId("test-cluster");
        props.setReconcileEnabled(false);

        catalog = new MetricCodeCatalog();
        mappingService = new MappingService(jdbc, catalog);
        TemplateResourceRenderer renderer = new TemplateResourceRenderer(props, mappingService, catalog);
        collector = mock(CollectorClient.class);
        prom = mock(PrometheusClient.class);
        FeatureAudit audit = mock(FeatureAudit.class);

        templateService = new TemplateService(jdbc, mappingService, catalog, renderer, collector, audit);
        bindingService = new BindingService(jdbc, templateService, renderer, collector, prom, props, audit);
    }

    @Test
    void catalogQueryAndValidation() {
        Map<String, Object> res = catalog.query("kube-apiserver", "request");
        assertTrue(((Number) res.get("total")).intValue() > 0);
        assertFalse(((List<?>) res.get("families")).isEmpty());
        assertTrue(catalog.contains("apiserver.request_total"));
        assertThrows(FeatureException.class, () -> catalog.query("not-a-component", null));
    }

    @Test
    void mappingCrudPublishImmutabilityAndPromql() {
        Map<String, Object> created = mappingService.create(Map.of(
                "mapping_key", "f1-test-req-total",
                "component_type", "kube-apiserver",
                "target_metric_code", "apiserver.request_total",
                "source_metric", "apiserver_request_total",
                "tag_mappings", Map.of("verb", "verb")));
        long id = ((Number) created.get("id")).longValue();
        assertEquals("DRAFT", created.get("status"));

        Map<String, Object> published = mappingService.publish(id);
        assertEquals("PUBLISHED", published.get("status"));
        assertNotNull(published.get("digest"));

        FeatureException ex = assertThrows(FeatureException.class,
                () -> mappingService.update(id, Map.of("source_metric", "other_metric")));
        assertEquals(409, ex.getStatus());

        String promql = mappingService.effectivePromql(mappingService.get(id), Map.of("namespace", "default"));
        assertNotNull(promql);
        assertTrue(promql.contains("apiserver_request_total"), promql);

        assertEquals("ARCHIVED", mappingService.archive(id).get("status"));
    }

    @Test
    void templateDraftPublishDigestAndPreviewDryRun() throws Exception {
        templateService.seedDefaults();
        Map<String, Object> created = templateService.create(Map.of(
                "component_type", "kube-apiserver",
                "template_key", "t-api-custom",
                "name", "Custom API template",
                "metrics", List.of("apiserver.request_total", "apiserver.request_rate")));
        long id = ((Number) created.get("id")).longValue();
        assertEquals("DRAFT", created.get("status"));

        Map<String, Object> published = templateService.publish(id);
        assertEquals("PUBLISHED", published.get("status"));
        assertNotNull(published.get("digest"));

        assertThrows(FeatureException.class, () -> templateService.update(id, Map.of("name", "new")));
        Map<String, Object> draft2 = templateService.createDraft(id, Map.of("name", "Custom API v2"));
        assertEquals(2, ((Number) draft2.get("version")).intValue());
        assertEquals("DRAFT", draft2.get("status"));

        Map<String, Object> exported = templateService.exportTemplate(id);
        assertNotNull(exported.get("template_key"));

        ObjectMapper om = new ObjectMapper();
        when(collector.post(eq("/internal/v1/observability/resources/apply"), any()))
                .thenReturn(om.readTree("{\"results\":[],\"applied_count\":0,\"unchanged_count\":1}"));
        Map<String, Object> preview = templateService.preview(Map.of(
                "template_id", id, "apply_dry_run", true));
        assertEquals(Boolean.TRUE, preview.get("valid"));
        assertFalse(((List<?>) preview.get("resources")).isEmpty());
        assertNotNull(preview.get("dry_run_results"));
    }

    @Test
    void bindingApplyDryRunDiffSyncRollbackUnbind() throws Exception {
        templateService.seedDefaults();
        List<Map<String, Object>> list = (List<Map<String, Object>>) templateService.list("kube-apiserver", "PUBLISHED").get("items");
        long tplId = ((Number) list.get(0).get("id")).longValue();

        ObjectMapper om = new ObjectMapper();
        when(collector.post(eq("/internal/v1/observability/resources/apply"), any()))
                .thenAnswer(inv -> {
                    Map<String, Object> body = inv.getArgument(1);
                    return om.readTree("{\"dry_run\":" + body.get("dry_run")
                            + ",\"applied_count\":1,\"unchanged_count\":0,\"results\":[]}");
                });
        when(prom.getData(anyString(), any())).thenReturn(om.readTree("{\"activeTargets\":[]}"));

        Map<String, Object> bound = bindingService.bind(tplId, Map.of());
        assertEquals("BOUND", bound.get("status"));
        long bindingId = ((Number) bound.get("id")).longValue();

        verify(collector, atLeastOnce()).post(eq("/internal/v1/observability/resources/apply"), any());

        clearInvocations(collector);
        Map<String, Object> dryRun = bindingService.sync(bindingId, Map.of("dry_run", true));
        assertNotNull(dryRun.get("diff"));
        verify(collector, never()).post(eq("/internal/v1/observability/resources/apply"), any());

        Map<String, Object> diff = bindingService.diff(bindingId);
        assertNotNull(diff);

        Map<String, Object> synced = bindingService.sync(bindingId, Map.of("dry_run", false));
        assertEquals("BOUND", synced.get("status"));

        Map<String, Object> unbound = bindingService.unbind(bindingId);
        assertEquals("UNBOUND", unbound.get("status"));
    }
}
