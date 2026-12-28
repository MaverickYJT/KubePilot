package com.kubepilot.server.controller;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.kubepilot.server.client.CollectorClient;
import com.kubepilot.server.error.GlobalExceptionHandler;
import com.kubepilot.server.error.HttpErrorException;
import com.kubepilot.server.error.KubernetesRequestException;
import com.kubepilot.server.error.KubernetesUnavailableException;
import com.kubepilot.server.error.PrometheusUnavailableException;
import com.kubepilot.server.service.AuditService;
import com.kubepilot.server.service.DeploymentService;
import com.kubepilot.server.service.MonitoringService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ApiContractWebMvcTest {
    private CollectorClient collector;
    private DeploymentService deploymentService;
    private AuditService auditService;
    private MonitoringService monitoringService;
    private RedisConnectionFactory redisFactory;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        collector = mock(CollectorClient.class);
        deploymentService = mock(DeploymentService.class);
        auditService = mock(AuditService.class);
        monitoringService = mock(MonitoringService.class);
        redisFactory = mock(RedisConnectionFactory.class);

        ObjectMapper mapper = new ObjectMapper()
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .setSerializationInclusion(JsonInclude.Include.ALWAYS)
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        MappingJackson2HttpMessageConverter converter = new MappingJackson2HttpMessageConverter(mapper);

        mvc = MockMvcBuilders.standaloneSetup(
                        new KubernetesController(collector),
                        new DeploymentController(deploymentService),
                        new AuditController(auditService),
                        new MonitoringController(monitoringService),
                        new HealthController(auditService, redisFactory))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(converter)
                .build();
    }

    @Test
    void healthLiveAndReadyShapes() throws Exception {
        mvc.perform(get("/api/v1/health/live"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("success"))
                .andExpect(jsonPath("$.message").value("Success"))
                .andExpect(jsonPath("$.data.status").value("ok"))
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.nullValue()));

        RedisConnection connection = mock(RedisConnection.class);
        when(redisFactory.getConnection()).thenReturn(connection);
        mvc.perform(get("/api/v1/health/ready"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("ready"))
                .andExpect(jsonPath("$.data.dependencies.database.status").value("ready"))
                .andExpect(jsonPath("$.data.dependencies.redis.status").value("ready"))
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.nullValue()));

        doThrow(new RuntimeException("db down")).when(auditService).checkDatabase();
        mvc.perform(get("/api/v1/health/ready"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("readiness_check_failed"))
                .andExpect(jsonPath("$.message").value("One or more dependencies are unavailable"))
                .andExpect(jsonPath("$.data.status").value("not_ready"))
                .andExpect(jsonPath("$.data.dependencies.database.status").value("error"))
                .andExpect(jsonPath("$.error").doesNotExist());
    }

    @Test
    void deploymentControllerHeaderAndEnvelopeContracts() throws Exception {
        mvc.perform(post("/api/v1/deployments").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"a\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("validation_error"))
                .andExpect(jsonPath("$.message").value("Invalid request parameters"))
                .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.error.code").value("validation_error"));

        mvc.perform(post("/api/v1/deployments").header("Idempotency-Key", "x".repeat(129))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("validation_error"));

        when(deploymentService.create(any(), eq("k1"))).thenReturn(new ObjectMapper().createObjectNode().put("ok", true));
        mvc.perform(post("/api/v1/deployments").header("Idempotency-Key", "k1")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value("success"))
                .andExpect(jsonPath("$.data.ok").value(true))
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.nullValue()));

        when(deploymentService.get("default", "api")).thenThrow(new HttpErrorException(404, "Kubernetes API request failed"));
        mvc.perform(get("/api/v1/deployments/default/api"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("http_error"))
                .andExpect(jsonPath("$.message").value("Kubernetes API request failed"));

        mvc.perform(get("/api/v1/deployments").param("namespace", ""))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("validation_error"));
    }

    @Test
    void kubernetesAndMonitoringErrorContracts() throws Exception {
        when(collector.get("/internal/v1/nodes")).thenThrow(new KubernetesRequestException(403, false));
        mvc.perform(get("/api/v1/kubernetes/nodes"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("kubernetes_error"))
                .andExpect(jsonPath("$.message").value("Kubernetes API request failed"));

        when(collector.get("/internal/v1/cluster")).thenThrow(new KubernetesUnavailableException());
        mvc.perform(get("/api/v1/kubernetes/cluster"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("kubernetes_unavailable"))
                .andExpect(jsonPath("$.message").value("Kubernetes client could not be initialized"));

        mvc.perform(get("/api/v1/kubernetes/pods").param("limit", "501"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("validation_error"));

        when(monitoringService.clusterOverview()).thenThrow(new PrometheusUnavailableException());
        mvc.perform(get("/api/v1/monitoring/cluster/overview"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("prometheus_unavailable"))
                .andExpect(jsonPath("$.message").value("Monitoring data source is unavailable"));

        when(monitoringService.queryHistory(anyString(), any(), any(), anyLong(), any(), any(), any(), any()))
                .thenThrow(new HttpErrorException(422, "Unsupported metric type"));
        mvc.perform(get("/api/v1/monitoring/query")
                        .param("metric", "bad_metric")
                        .param("start", "2026-12-28T00:00:00Z")
                        .param("end", "2026-12-28T00:10:00Z"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("http_error"))
                .andExpect(jsonPath("$.message").value("Unsupported metric type"));

        mvc.perform(get("/api/v1/monitoring/query")
                        .param("metric", "node_cpu")
                        .param("start", "2026-12-28T00:00:00Z")
                        .param("end", "2026-12-28T00:10:00Z")
                        .param("step", "5"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("validation_error"));
    }

    @Test
    void auditEndpointsValidationAndNotFoundContracts() throws Exception {
        when(auditService.getRequestStatus("req-1")).thenReturn(null);
        mvc.perform(get("/api/v1/audits/request-status").param("request_id", "req-1"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("http_error"))
                .andExpect(jsonPath("$.message").value("Request status not found"));

        mvc.perform(get("/api/v1/audits/request-status"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("validation_error"));

        mvc.perform(get("/api/v1/audits/abc"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("validation_error"));

        mvc.perform(get("/api/v1/audits").param("page", "0"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("validation_error"));

        mvc.perform(get("/api/v1/audits").param("start_time", "bad-date"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("validation_error"));

        when(auditService.list(any(), any(), any(), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(Map.of("items", List.of(), "total", 0L, "page", 1, "page_size", 20));
        mvc.perform(get("/api/v1/audits"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(0));
    }
}
