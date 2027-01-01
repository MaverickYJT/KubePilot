package com.kubepilot.server.f3;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.env.MockEnvironment;

import com.kubepilot.server.client.CollectorClient;
import com.kubepilot.server.config.AppProperties;
import com.kubepilot.server.observability.FeatureAudit;
import com.kubepilot.server.observability.FeatureJson;
import com.kubepilot.server.observability.ObservabilityProperties;
import com.kubepilot.server.observability.WebhookSender;
import com.kubepilot.server.service.AuditService;

import static org.mockito.Mockito.mock;

abstract class F3TestSupport {
    protected JdbcTemplate jdbc;
    protected ObservabilityProperties properties;
    protected CollectorClient collector;
    protected WebhookSender webhook;
    protected FeatureAudit audit;
    protected EventCenterService eventService;
    protected EventAlertService alertService;

    @BeforeEach
    void initF3Database() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:f3_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ResourceDatabasePopulator populator = new ResourceDatabasePopulator(
                new ClassPathResource("observability-schema.sql"));
        populator.setContinueOnError(false);
        populator.execute(ds);

        jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS operation_audits (
                    id SERIAL PRIMARY KEY,
                    action VARCHAR(32) NOT NULL,
                    resource_type VARCHAR(64) NOT NULL DEFAULT 'deployment',
                    resource_name VARCHAR(253) NOT NULL,
                    namespace VARCHAR(63) NOT NULL,
                    operator VARCHAR(255) NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    request_data CLOB NOT NULL,
                    error_message VARCHAR(512),
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    error_type VARCHAR(128),
                    finished_at TIMESTAMP WITH TIME ZONE,
                    request_id VARCHAR(128) UNIQUE,
                    request_fingerprint VARCHAR(64),
                    result_data CLOB
                )
                """);
        properties = new ObservabilityProperties();
        properties.setClusterId("test-cluster");
        collector = mock(CollectorClient.class);
        webhook = mock(WebhookSender.class);
        AuditService auditService = new AuditService(jdbc, FeatureJson.MAPPER);
        audit = new FeatureAudit(auditService, new AppProperties(new MockEnvironment()));
        eventService = new EventCenterService(jdbc, collector, properties, audit);
        alertService = new EventAlertService(jdbc, properties, audit, webhook);
    }

    protected Map<String, Object> event(String uid, String namespace, String type, String reason,
                                        String message, long lastTimeMs) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("event_uid", uid);
        map.put("namespace", namespace);
        map.put("type", type);
        map.put("reason", reason);
        map.put("message", message);
        map.put("involved_kind", "Pod");
        map.put("involved_name", uid + "-pod");
        map.put("pod_name", uid + "-pod");
        map.put("workload_kind", "Deployment");
        map.put("workload_name", "app-" + namespace);
        map.put("node_name", "node-1");
        map.put("count", 1);
        map.put("first_time_ms", lastTimeMs - 1000L);
        map.put("last_time_ms", lastTimeMs);
        map.put("resource_version", "1");
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("app", "demo");
        labels.put("namespace", namespace);
        map.put("labels", labels);
        return map;
    }

    protected long auditCount(String action) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM operation_audits WHERE action = ?", Long.class, action);
        return count == null ? 0L : count;
    }

    protected List<String> auditActions() {
        return jdbc.queryForList("SELECT action FROM operation_audits", String.class);
    }

    protected long scalarLong(String sql, Object... args) {
        Long v = jdbc.queryForObject(sql, Long.class, args);
        return v == null ? 0L : v;
    }
}
