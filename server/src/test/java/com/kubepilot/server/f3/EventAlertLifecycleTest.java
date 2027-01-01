package com.kubepilot.server.f3;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.kubepilot.server.observability.FeatureJson;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EventAlertLifecycleTest extends F3TestSupport {

    @Test
    void builtinOomRuleFiresAndSupportsAckSilenceResolveAndDelete() {
        long now = Instant.now().toEpochMilli();
        ArrayNode events = FeatureJson.MAPPER.createArrayNode();
        events.add(FeatureJson.MAPPER.valueToTree(event("ev-oom-1", "prod", "Warning", "OOMKilling",
                "Container exceeded memory limit OOMKilled", now)));

        ObjectNode page = FeatureJson.MAPPER.createObjectNode();
        page.put("next_cursor", "cur-1");
        page.put("has_more", false);
        page.put("resource_version", "rv-1");
        page.set("items", events);
        when(collector.get(eq("/internal/v1/observability/events"), anyMap())).thenReturn(page);

        Map<String, Object> sync = eventService.syncManual();
        assertFalse(sync.containsKey("sync_error"), String.valueOf(sync));
        assertTrue(((Number) sync.get("synced_count")).longValue() >= 1L, String.valueOf(sync));

        alertService.seedBuiltinRules();
        Map<String, Object> oomRuleRow = jdbc.queryForMap("SELECT * FROM k8s_event_alert_rules WHERE rule_key = 'k8s-oom'");
        alertService.evaluateRule(oomRuleRow, System.currentTimeMillis());
        Map<String, Object> eval = alertService.evaluateNow();
        assertTrue(((Number) eval.get("firing")).longValue() >= 1, String.valueOf(eval));

        List<Map<String, Object>> firing = jdbc.queryForList(
                "SELECT * FROM k8s_event_alerts WHERE status = 'FIRING'");
        assertFalse(firing.isEmpty());
        long alertId = ((Number) firing.get(0).get("id")).longValue();
        long ruleId = ((Number) firing.get(0).get("rule_id")).longValue();

        Map<String, Object> acked = alertService.ackAlert(alertId, Map.of("operator", "tester"));
        assertEquals(Boolean.TRUE, acked.get("acknowledged"));

        Map<String, Object> silenced = alertService.silenceRule(ruleId, Map.of("duration_seconds", 600));
        assertNotNull(jdbc.queryForObject("SELECT silence_until_ms FROM k8s_event_alert_rules WHERE id = ?",
                Long.class, ruleId));
        assertEquals(Boolean.TRUE, silenced.get("enabled"));
        List<String> states = jdbc.queryForList(
                "SELECT notification_status FROM k8s_event_alerts WHERE rule_id = ?", String.class, ruleId);
        assertTrue(states.contains("SUPPRESSED"));

        alertService.silenceRule(ruleId, Map.of("duration_seconds", 0));
        List<String> afterUnsilence = jdbc.queryForList(
                "SELECT notification_status FROM k8s_event_alerts WHERE rule_id = ?", String.class, ruleId);
        assertTrue(afterUnsilence.contains("PENDING"));

        Map<String, Object> recovered = alertService.resolveAlert(alertId);
        assertEquals("RECOVERED", recovered.get("status"));
        assertEquals(1L, auditCount("SILENCE"));

        Map<String, Object> custom = alertService.createRule(Map.of(
                "rule_key", "test-custom-reason",
                "name", "Custom reason rule",
                "mode", "SINGLE",
                "severity", "warning",
                "target_type", "local",
                "conditions", Map.of("reason_regex", "CustomReasonXYZ", "min_count", 1)));
        long customId = ((Number) custom.get("id")).longValue();
        Map<String, Object> deleted = alertService.deleteRule(customId);
        assertEquals(Boolean.TRUE, deleted.get("deleted"));
    }
}
