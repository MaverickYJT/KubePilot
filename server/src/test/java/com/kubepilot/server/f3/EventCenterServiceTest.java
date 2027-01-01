package com.kubepilot.server.f3;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.observability.FeatureJson;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EventCenterServiceTest extends F3TestSupport {
    private static final String PATH = "/internal/v1/observability/events";

    private JsonNode jsonNode(Object obj) {
        return FeatureJson.MAPPER.valueToTree(obj);
    }

    @Test
    void categorizeFollowsDocumentedPriority() {
        assertEquals("health", EventCenterService.categorize(Map.of("reason", "OOMKilling", "message", "x")));
        assertEquals("health", EventCenterService.categorize(Map.of("reason", "Killing", "message", "OutOfMemory error")));
        assertEquals("scheduling", EventCenterService.categorize(Map.of("reason", "FailedScheduling", "message", "0/3 nodes")));
        assertEquals("scheduling", EventCenterService.categorize(Map.of("reason", "FailedScheduling", "message", "Insufficient cpu")));
        assertEquals("lifecycle", EventCenterService.categorize(Map.of("reason", "BackOff", "message", "back-off restarting")));
        assertEquals("lifecycle", EventCenterService.categorize(Map.of("reason", "FailedMount", "message", "mount volume")));
        assertEquals("lifecycle", EventCenterService.categorize(Map.of("reason", "Started", "message", "Started container")));
        assertEquals("health", EventCenterService.categorize(Map.of("reason", "Unhealthy", "message", "Liveness probe failed")));
        assertEquals("network", EventCenterService.categorize(Map.of("reason", "NetworkNotReady", "message", "CNI failed")));
        assertEquals("storage", EventCenterService.categorize(Map.of("reason", "VolumeResize", "message", "PVC resizing")));
        assertEquals("security", EventCenterService.categorize(Map.of("reason", "Forbidden", "message", "RBAC denied")));
        assertEquals("workload", EventCenterService.categorize(Map.of("reason", "ScalingReplicaSet", "involved_kind", "Deployment")));
        assertEquals("node", EventCenterService.categorize(Map.of("reason", "NodeNotReady", "involved_kind", "Node")));
        assertEquals("other", EventCenterService.categorize(Map.of("reason", "SomethingElse", "involved_kind", "ConfigMap")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void ingestUpsertDedupAndTombstoneNeverDeletesHistory() {
        long base = 1_800_000_000_000L;
        Map<String, Object> first = event("e1", "prod", "Warning", "OOMKilled", "oom happened", base);
        int n1 = eventService.ingestBatch(List.of(first, event("e2", "dev", "Normal", "Started", "ok", base + 5000)));
        assertEquals(2, n1);

        Map<String, Object> update = event("e1", "prod", "Warning", "OOMKilled", "oom happened twice", base + 60000);
        update.put("count", 7L);
        update.put("labels", Map.of("app", "changed"));
        assertEquals(1, eventService.ingestBatch(List.of(update)));

        // Tombstones for existing and unknown events must not delete or insert rows.
        Map<String, Object> tombstone = event("e1", "prod", "Warning", "OOMKilled", "deleted", base + 90000);
        tombstone.put("change_type", "DELETED");
        Map<String, Object> newTombstone = event("e-new", "prod", "Normal", "Killing", "deleted", base + 90000);
        newTombstone.put("change_type", "DELETED");
        assertEquals(0, eventService.ingestBatch(List.of(tombstone, newTombstone, Map.of())));

        assertEquals(2, scalarLong("SELECT COUNT(*) FROM k8s_events"));
        Map<String, Object> list = eventService.listEvents(Map.of("pod_name", "e1-pod"));
        assertEquals(1L, FeatureJson.longValue(list.get("total"), 0));
        Map<String, Object> item = (Map<String, Object>) ((List<?>) list.get("items")).get(0);
        assertEquals(7L, FeatureJson.longValue(item.get("count"), 0));
        assertEquals("oom happened twice", item.get("message"));
        assertEquals("health", item.get("category"));
        assertEquals("changed", ((Map<String, Object>) item.get("labels")).get("app"));
        assertNotNull(item.get("last_time"));
        assertNotNull(item.get("ingest_time"));
        assertNotNull(item.get("created_at"));
        assertFalse(item.containsKey("raw_json"));
        assertFalse(item.containsKey("labels_json"));
        assertFalse(item.containsKey("raw"));

        long id = FeatureJson.longValue(item.get("id"), 0);
        Map<String, Object> detail = eventService.getEvent(id);
        assertTrue(detail.containsKey("raw"));
        assertTrue(detail.get("raw") instanceof Map);
        assertFalse(detail.containsKey("raw_json"));

        assertThrows(FeatureException.class, () -> eventService.getEvent(999999L));

        // Time fallbacks: RFC3339 text and missing time fields.
        Map<String, Object> textTime = event("e-time", "dev", "Normal", "Started", "msg", 0L);
        textTime.put("last_time_ms", 0L);
        textTime.put("last_time", "2027-01-01T00:00:00Z");
        eventService.ingestBatch(List.of(textTime));
        Long parsed = jdbc.queryForObject("SELECT last_time_ms FROM k8s_events WHERE event_uid = 'e-time'", Long.class);
        assertEquals(1_798_761_600_000L, parsed.longValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void syncUsesResetFirstThenCursorPaginatesUpTo20AndRecordsErrors() {
        long now = System.currentTimeMillis();
        JsonNode page1 = jsonNode(Map.of(
                "items", List.of(event("s1", "ns", "Normal", "Started", "m", now)),
                "next_cursor", "10", "has_more", true,
                "status", Map.of("watch_connected", true, "resource_version", "rv-1")));
        JsonNode page2 = jsonNode(Map.of(
                "items", List.of(event("s2", "ns", "Warning", "FailedScheduling", "m", now)),
                "next_cursor", "11", "has_more", false,
                "status", Map.of("watch_connected", true, "resource_version", "rv-2")));

        when(collector.get(eq(PATH), anyMap())).thenAnswer(inv -> {
            Map<String, String> q = inv.getArgument(1);
            if (q.containsKey("reset")) {
                return page1;
            }
            assertEquals("10", q.get("cursor"));
            assertEquals("500", q.get("limit"));
            return page2;
        });

        Map<String, Object> status = eventService.syncManual();
        assertFalse(status.containsKey("sync_error"));
        assertEquals(2, ((Number) status.get("synced_count")).intValue());
        verify(collector).get(eq(PATH), argThat(q -> "true".equals(q.get("reset")) && "1000".equals(q.get("limit"))));

        Map<String, Object> checkpoint = (Map<String, Object>) status.get("checkpoint");
        assertEquals("11", checkpoint.get("cursor"));
        assertEquals(true, checkpoint.get("watch_connected"));
        assertEquals("", checkpoint.get("last_error"));
        assertNotNull(checkpoint.get("last_sync_at"));
        assertEquals(2L, ((Map<String, Object>) status.get("database")).get("total"));

        // Subsequent sync without reset, incremental cursor.
        clearInvocations(collector);
        JsonNode emptyPage = jsonNode(Map.of("items", List.of(), "next_cursor", "12", "has_more", false,
                "status", Map.of("watch_connected", true, "resource_version", "rv-3")));
        when(collector.get(eq(PATH), anyMap())).thenReturn(emptyPage);
        eventService.syncManual();
        verify(collector).get(eq(PATH), argThat(q -> !q.containsKey("reset") && "11".equals(q.get("cursor")) && "500".equals(q.get("limit"))));

        // Page cap: always has_more=true stops at 20 pages.
        clearInvocations(collector);
        when(collector.get(eq(PATH), anyMap())).thenAnswer(inv -> {
            Map<String, String> q = inv.getArgument(1);
            long cur = Long.parseLong(q.getOrDefault("cursor", "12"));
            return jsonNode(Map.of("items", List.of(), "next_cursor", String.valueOf(cur + 1), "has_more", true,
                    "status", Map.of("watch_connected", true)));
        });
        Map<String, Object> capped = eventService.syncManual();
        assertEquals(20L, FeatureJson.longValue(capped.get("pages"), 0));
        verify(collector, times(20)).get(eq(PATH), anyMap());

        // reset_required snapshot is ingested idempotently.
        clearInvocations(collector);
        when(collector.get(eq(PATH), anyMap())).thenReturn(jsonNode(Map.of(
                "items", List.of(event("s1", "ns", "Warning", "OOMKilled", "oom-again", now + 1000)),
                "next_cursor", "100", "has_more", false, "reset_required", true,
                "status", Map.of("watch_connected", true, "resource_version", "rv-9"))));
        Map<String, Object> resetStatus = eventService.syncManual();
        assertEquals("100", ((Map<String, Object>) resetStatus.get("checkpoint")).get("cursor"));
        assertEquals(1L, scalarLong("SELECT COUNT(*) FROM k8s_events WHERE event_uid = 's1'"));
        assertEquals("oom-again", jdbc.queryForObject("SELECT message FROM k8s_events WHERE event_uid = 's1'", String.class));

        // Unreachable Go collector updates last_error and returns status rather than throwing.
        when(collector.get(eq(PATH), anyMap())).thenThrow(new RuntimeException("collector connection refused"));
        Map<String, Object> failed = eventService.syncManual();
        assertEquals("collector connection refused", failed.get("sync_error"));
        Map<String, Object> failedCp = (Map<String, Object>) failed.get("checkpoint");
        assertEquals("100", failedCp.get("cursor"));
        assertTrue(String.valueOf(failedCp.get("last_error")).contains("collector connection refused"));

        // Resync triggers reset=true and audit RESYNC.
        when(collector.get(eq(PATH), anyMap())).thenReturn(emptyPage);
        long before = auditCount("RESYNC");
        Map<String, Object> resynced = eventService.resyncManual();
        assertTrue(auditCount("RESYNC") > before);
        assertEquals(1L, FeatureJson.longValue(((Map<String, Object>) resynced.get("checkpoint")).get("resync_count"), 0));
    }

    @Test
    @SuppressWarnings("unchecked")
    void listFiltersKeywordRegexTimeAndPagination() {
        long now = System.currentTimeMillis();
        List<Map<String, Object>> items = List.of(
                event("a", "prod", "Warning", "OOMKilled", "Memory limit exceeded", now - 3000),
                event("b", "prod", "Warning", "BackOff", "CrashLoopBackOff restarting", now - 2000),
                event("c", "dev", "Normal", "Started", "Container started ok", now - 1000),
                event("d", "dev", "Warning", "FailedScheduling", "Insufficient cpu on node", now));
        eventService.ingestBatch(items);

        Map<String, Object> byNs = eventService.listEvents(Map.of("namespace", "prod"));
        assertEquals(2L, byNs.get("total"));
        Map<String, Object> firstItem = (Map<String, Object>) ((List<?>) byNs.get("items")).get(0);
        assertEquals("b", firstItem.get("event_uid")); // default last_time_ms DESC

        assertEquals(1L, eventService.listEvents(Map.of("namespace", "dev", "type", "Normal")).get("total"));
        assertEquals(2L, eventService.listEvents(Map.of("category", "lifecycle")).get("total"));
        assertEquals(1L, eventService.listEvents(Map.of("keyword", "insufficient")).get("total"));
        assertEquals(1L, eventService.listEvents(Map.of("keyword", "memory limit")).get("total"));
        assertEquals(1L, eventService.listEvents(Map.of("keyword", "started")).get("total")); // reason match
        assertEquals(4L, eventService.listEvents(Map.of("start", String.valueOf((now - 3500) / 1000))).get("total"));
        assertEquals(1L, eventService.listEvents(Map.of("end", FeatureJson.iso(now - 2500))).get("total"));

        Map<String, Object> regexResult = eventService.listEvents(Map.of(
                "namespace", "prod", "reason_regex", "OOM.*|Back.*", "page", "2", "page_size", "1"));
        assertEquals(2L, regexResult.get("total"));
        assertEquals(1, ((List<?>) regexResult.get("items")).size());
        assertEquals("a", ((Map<String, Object>) ((List<?>) regexResult.get("items")).get(0)).get("event_uid"));

        Map<String, Object> msgRegex = eventService.listEvents(Map.of("message_regex", "^Container.*"));
        assertEquals(1L, msgRegex.get("total"));

        FeatureException ex = assertThrows(FeatureException.class,
                () -> eventService.listEvents(Map.of("reason_regex", "[")));
        assertEquals(422, ex.getStatus());
    }

    @Test
    @SuppressWarnings("unchecked")
    void summaryUsesSqlGroupByAndAlignedTrendBuckets() {
        long now = System.currentTimeMillis();
        long hour = 3_600_000L;
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            items.add(event("w" + i, "prod", "Warning", "OOMKilled", "oom", now - 2 * hour + i * 1000));
        }
        items.add(event("n1", "prod", "Normal", "Started", "ok", now - hour));
        items.add(event("n2", "dev", "Normal", "Pulled", "pulled", now - 10_000));
        eventService.ingestBatch(items);

        Map<String, Object> summary = eventService.summary(Map.of("bucket_seconds", "3600"));
        assertEquals(5L, summary.get("total"));
        assertEquals(3L, summary.get("warning_count"));
        assertEquals(2L, summary.get("normal_count"));
        List<Map<String, Object>> byType = (List<Map<String, Object>>) summary.get("by_type");
        assertEquals(2, byType.size());
        assertTrue(byType.stream().anyMatch(m -> m.get("name").equals("Warning") && FeatureJson.longValue(m.get("value"), 0) == 3L));

        List<Map<String, Object>> trend = (List<Map<String, Object>>) summary.get("trend");
        assertFalse(trend.isEmpty());
        long sumTrend = trend.stream().mapToLong(m -> FeatureJson.longValue(m.get("count"), 0)).sum();
        assertEquals(5L, sumTrend);
        for (int i = 0; i < trend.size(); i++) {
            assertNotNull(trend.get(i).get("bucket_start"));
            assertEquals(0L, FeatureJson.longValue(trend.get(i).get("bucket_start_ms"), 0) % hour);
            if (i > 0) {
                assertTrue(FeatureJson.longValue(trend.get(i).get("bucket_start_ms"), 0)
                        > FeatureJson.longValue(trend.get(i - 1).get("bucket_start_ms"), 0));
            }
        }

        Map<String, Object> filtered = eventService.summary(Map.of("namespace", "prod", "pod_name", "w0-pod", "type", "Warning"));
        assertEquals(1L, filtered.get("total"));
        assertEquals(1L, filtered.get("warning_count"));
        assertEquals(0L, filtered.get("normal_count"));
    }
}
