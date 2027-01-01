package com.kubepilot.server.f3;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.observability.FeatureAudit;
import com.kubepilot.server.observability.ObservabilityProperties;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EventExportAndSecurityTest {
    private static final AtomicLong DB_SEQ = new AtomicLong();

    private JdbcTemplate jdbc;
    private ObservabilityProperties props;
    private FeatureAudit audit;
    private EventCenterService service;

    @BeforeEach
    void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:f3export_" + DB_SEQ.incrementAndGet() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=false");
        ds.setUser("sa");
        new ResourceDatabasePopulator(new ClassPathResource("observability-schema.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        props = new ObservabilityProperties();
        props.setMaxExportRows(100);
        audit = mock(FeatureAudit.class);
        service = new EventCenterService(jdbc, null, props, audit);
    }

    @Test
    void csvHasUtf8BomFormulaProtectionAndExportAudit() {
        long now = System.currentTimeMillis();
        insertEvent("ev-1", "Normal", "Pulled", "Pod", "normal-pod", "started ok", now);
        insertEvent("ev-2", "Warning", "Failed", "=cmd", "evil-pod", "+SUM(1,2)", now);

        assertEquals("'=1+1", EventCenterService.csvCell("=1+1"));
        assertEquals("'+x", EventCenterService.csvCell("+x"));
        assertEquals("'-x", EventCenterService.csvCell("-x"));
        assertEquals("'@x", EventCenterService.csvCell("@x"));
        assertEquals("\"a\"\"b,c\"", EventCenterService.csvCell("a\"b,c"));

        EventCenterService.ExportPayload csv = service.export(Map.of("format", "csv"));
        assertEquals(2, csv.count());
        assertTrue(csv.contentType().contains("text/csv"));
        byte[] bytes = csv.bytes();
        assertEquals((byte) 0xEF, bytes[0]);
        assertEquals((byte) 0xBB, bytes[1]);
        assertEquals((byte) 0xBF, bytes[2]);
        String text = new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
        assertTrue(text.contains("event_uid,namespace"), text);
        assertFalse(text.contains(",=cmd,"), text);

        verify(audit, atLeastOnce()).success(eq("EXPORT"), anyString(), any(), any(), any(), any());

        EventCenterService.ExportPayload json = service.export(Map.of("format", "json"));
        assertEquals("application/json", json.contentType());
        assertDoesNotThrow(() -> new ObjectMapper().readTree(json.bytes()));
    }

    @Test
    void exportLimitExceededReturns422() {
        props.setMaxExportRows(1);
        long now = System.currentTimeMillis();
        insertEvent("ev-1", "Normal", "Pulled", "Pod", "p1", "m1", now);
        insertEvent("ev-2", "Normal", "Pulled", "Pod", "p2", "m2", now);

        FeatureException ex = assertThrows(FeatureException.class, () -> service.export(Map.of("format", "csv")));
        assertEquals(422, ex.getStatus());
        assertEquals("export_limit_exceeded", ex.getCode());
    }

    private void insertEvent(String uid, String type, String reason, String kind, String name, String message, long now) {
        jdbc.update("""
                INSERT INTO k8s_events (event_uid, cluster_id, namespace, type, reason, category, message,
                  involved_kind, involved_name, count, last_time_ms, ingest_time_ms, labels_json, raw_json)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, uid, "default", "default", type, reason, "other", message, kind, name, 1, now, now, "{}", "{}");
    }
}
