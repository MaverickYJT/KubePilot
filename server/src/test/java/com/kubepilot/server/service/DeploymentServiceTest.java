package com.kubepilot.server.service;

import java.time.OffsetDateTime;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.kubepilot.server.client.CollectorClient;
import com.kubepilot.server.config.AppProperties;
import com.kubepilot.server.error.HttpErrorException;
import com.kubepilot.server.error.KubernetesRequestException;
import com.kubepilot.server.error.KubernetesUnavailableException;
import com.kubepilot.server.error.RequestValidationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DeploymentServiceTest {
    private CollectorClient collector;
    private AuditService audit;
    private WorkloadTrackingService tracking;
    private AppProperties properties;
    private DeploymentService service;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        collector = mock(CollectorClient.class);
        audit = mock(AuditService.class);
        tracking = mock(WorkloadTrackingService.class);
        properties = mock(AppProperties.class);
        when(properties.getWorkloadNamespace()).thenReturn("kubepilot");
        when(properties.getDevOperator()).thenReturn("local-dev");
        service = new DeploymentService(collector, audit, tracking, properties, mapper);
    }

    private JsonNode body(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private AuditService.AuditRow row(String status, String resultJson) {
        return new AuditService.AuditRow(1L, "CREATE", "deployment", "api", "kubepilot", "local-dev",
                status, "{}", "req-1", "fp", resultJson, null, null, OffsetDateTime.now(), null);
    }

    private JsonNode createPayload() {
        return body("{\"name\":\"api\",\"namespace\":\"kubepilot\",\"container_name\":\"api\",\"image\":\"nginx:1\"}");
    }

    @Test
    void createSuccessWritesAuditAndReturnsResult() {
        AuditService.Acquisition acq = new AuditService.Acquisition(row("PENDING", null), true);
        when(audit.acquire(eq("req-1"), eq("CREATE"), eq("api"), eq("kubepilot"), eq("local-dev"), anyMap()))
                .thenReturn(acq);
        ObjectNode result = mapper.createObjectNode().put("ok", true);
        when(collector.post(eq("/internal/v1/deployments"), anyMap())).thenReturn(result);

        JsonNode returned = service.create(createPayload(), "req-1");
        assertEquals(result, returned);
        verify(audit).finish(same(acq.row()), eq("SUCCESS"), isNull(), isNull(), eq(result));
    }

    @Test
    void idempotentReplayReturnsCachedResultWithoutCallingKubernetes() {
        AuditService.Acquisition acq = new AuditService.Acquisition(row("SUCCESS", "{\"cached\":true}"), false);
        when(audit.acquire(any(), any(), any(), any(), any(), anyMap())).thenReturn(acq);

        JsonNode returned = service.create(createPayload(), "req-1");
        assertEquals(true, returned.get("cached").asBoolean());
        verifyNoInteractions(collector);
        verify(audit, never()).finish(any(), any(), any(), any(), any());
    }

    @Test
    void pendingOrFailedReplayReturns409WithSpecificMessage() {
        when(audit.acquire(any(), any(), any(), any(), any(), anyMap()))
                .thenReturn(new AuditService.Acquisition(row("PENDING", null), false));
        HttpErrorException pending = assertThrows(HttpErrorException.class, () -> service.create(createPayload(), "req-1"));
        assertEquals(409, pending.getStatus());
        assertEquals("request_id still in progress; reconcile the operation before submitting a new request", pending.getMessage());

        when(audit.acquire(any(), any(), any(), any(), any(), anyMap()))
                .thenReturn(new AuditService.Acquisition(row("FAILED", null), false));
        HttpErrorException failed = assertThrows(HttpErrorException.class, () -> service.create(createPayload(), "req-1"));
        assertEquals("request_id has an uncertain or failed outcome; reconcile the operation before submitting a new request", failed.getMessage());
        verifyNoInteractions(collector);
    }

    @Test
    void foreignNamespaceRejectedBeforeAudit() {
        HttpErrorException ex = assertThrows(HttpErrorException.class, () -> service.create(
                body("{\"name\":\"api\",\"namespace\":\"default\",\"container_name\":\"api\",\"image\":\"nginx\"}"), "req-1"));
        assertEquals(403, ex.getStatus());
        assertEquals("http_error", ex.getCode());
        verifyNoInteractions(audit, collector);

        HttpErrorException patchEx = assertThrows(HttpErrorException.class,
                () -> service.patch("default", "api", body("{\"resource_version\":\"1\"}"), "req-2"));
        assertEquals(403, patchEx.getStatus());
        verifyNoInteractions(audit, collector);

        HttpErrorException delEx = assertThrows(HttpErrorException.class,
                () -> service.delete("default", "api", "req-3"));
        assertEquals(403, delEx.getStatus());
        verifyNoInteractions(audit, collector);
    }

    @Test
    void validationRunsBeforeNamespaceCheck() {
        assertThrows(RequestValidationException.class, () -> service.patch("default", "api",
                body("{\"resource_version\":\"1\",\"replicas\":101}"), "req-1"));
        verifyNoInteractions(audit, collector);
    }

    @Test
    void k8sConflictRecordsFailedAuditAndReturnsHttp409HttpError() {
        when(audit.acquire(any(), any(), any(), any(), any(), anyMap()))
                .thenReturn(new AuditService.Acquisition(row("PENDING", null), true));
        when(collector.patch(anyString(), anyMap())).thenThrow(new KubernetesRequestException(409, false));

        HttpErrorException ex = assertThrows(HttpErrorException.class,
                () -> service.patch("kubepilot", "api", body("{\"resource_version\":\"1\",\"replicas\":2}"), "req-1"));
        assertEquals(409, ex.getStatus());
        assertEquals("http_error", ex.getCode());
        assertEquals("Kubernetes API request failed; inspect audit status before retrying", ex.getMessage());
        verify(audit).finish(any(), eq("FAILED"), eq("Conflict"), eq("Kubernetes operation failed"), isNull());
    }

    @Test
    void k8sServerErrorOutcomeUnknownRecordsUnknownAudit() {
        when(audit.acquire(any(), any(), any(), any(), any(), anyMap()))
                .thenReturn(new AuditService.Acquisition(row("PENDING", null), true));
        when(collector.post(anyString(), anyMap())).thenThrow(new KubernetesRequestException(503, true));

        HttpErrorException ex = assertThrows(HttpErrorException.class, () -> service.create(createPayload(), "req-1"));
        assertEquals(503, ex.getStatus());
        verify(audit).finish(any(), eq("UNKNOWN"), eq("OutcomeUnknown"), eq("Kubernetes operation outcome is unknown"), isNull());
    }

    @Test
    void k8sServerErrorKnownOutcomeRecordsFailedAudit() {
        when(audit.acquire(any(), any(), any(), any(), any(), anyMap()))
                .thenReturn(new AuditService.Acquisition(row("PENDING", null), true));
        when(collector.delete(anyString())).thenThrow(new KubernetesRequestException(502, false));

        HttpErrorException ex = assertThrows(HttpErrorException.class, () -> service.delete("kubepilot", "api", "req-1"));
        assertEquals(503, ex.getStatus());
        verify(audit).finish(any(), eq("FAILED"), eq("KubernetesError"), eq("Kubernetes operation failed"), isNull());
    }

    @Test
    void unavailableMapsToHttp503AndMarksUnknown() {
        when(audit.acquire(any(), any(), any(), any(), any(), anyMap()))
                .thenReturn(new AuditService.Acquisition(row("PENDING", null), true));
        when(collector.post(anyString(), anyMap())).thenThrow(new KubernetesUnavailableException());

        HttpErrorException ex = assertThrows(HttpErrorException.class, () -> service.create(createPayload(), "req-1"));
        assertEquals(503, ex.getStatus());
        assertEquals("Kubernetes client could not be initialized", ex.getMessage());
        verify(audit).finish(any(), eq("UNKNOWN"), eq("Unavailable"), eq("Kubernetes operation outcome is unknown"), isNull());
    }

    @Test
    void unknownExceptionRecordsUnknownAndRethrows() {
        when(audit.acquire(any(), any(), any(), any(), any(), anyMap()))
                .thenReturn(new AuditService.Acquisition(row("PENDING", null), true));
        when(collector.post(anyString(), anyMap())).thenThrow(new IllegalStateException("boom"));

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> service.create(createPayload(), "req-1"));
        assertEquals("boom", ex.getMessage());
        verify(audit).finish(any(), eq("UNKNOWN"), eq("OutcomeUnknown"), eq("Kubernetes operation outcome is unknown"), isNull());
    }

    @Test
    void readErrorsUseHttpErrorEnvelopeCodeAndStatusMapping() {
        doThrow(new KubernetesRequestException(404, false)).when(collector).get(anyString());
        HttpErrorException ex = assertThrows(HttpErrorException.class, () -> service.get("kubepilot", "api"));
        assertEquals(404, ex.getStatus());
        assertEquals("http_error", ex.getCode());

        doThrow(new KubernetesRequestException(500, false)).when(collector).get(anyString(), anyMap());
        HttpErrorException ex500 = assertThrows(HttpErrorException.class, () -> service.list(null, null, null));
        assertEquals(503, ex500.getStatus());
        assertEquals("http_error", ex500.getCode());
    }

    @Test
    void deleteSendsEmptyRequestDataAndReturnsDeletedTrue() {
        when(audit.acquire(any(), any(), any(), any(), any(), anyMap()))
                .thenReturn(new AuditService.Acquisition(row("PENDING", null), true));
        when(collector.delete(anyString())).thenReturn(mapper.createObjectNode().put("deleted", true));

        JsonNode result = service.delete("kubepilot", "api", "req-del");
        assertTrue(result.get("deleted").asBoolean());
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(audit).acquire(eq("req-del"), eq("DELETE"), eq("api"), eq("kubepilot"), eq("local-dev"), captor.capture());
        assertTrue(captor.getValue().isEmpty());
    }
}
