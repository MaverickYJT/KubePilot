package com.kubepilot.server.service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.kubepilot.server.client.CollectorClient;
import com.kubepilot.server.config.AppProperties;
import com.kubepilot.server.error.HttpErrorException;
import com.kubepilot.server.error.KubernetesRequestException;
import com.kubepilot.server.error.KubernetesUnavailableException;
import com.kubepilot.server.validation.DeploymentValidator;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

@Service
public class DeploymentService {
    private final CollectorClient collectorClient;
    private final AuditService auditService;
    private final WorkloadTrackingService trackingService;
    private final AppProperties properties;
    private final ObjectMapper objectMapper;

    public DeploymentService(CollectorClient collectorClient, AuditService auditService,
                             WorkloadTrackingService trackingService, AppProperties properties,
                             ObjectMapper objectMapper) {
        this.collectorClient = collectorClient;
        this.auditService = auditService;
        this.trackingService = trackingService;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    public JsonNode list(String namespace, String name, String labelSelector) {
        Map<String, String> query = new LinkedHashMap<>();
        if (namespace != null) {
            query.put("namespace", namespace);
        }
        if (name != null) {
            query.put("name", name);
        }
        if (labelSelector != null) {
            query.put("label_selector", labelSelector);
        }
        return read(() -> collectorClient.get("/internal/v1/deployments", query));
    }

    public JsonNode get(String namespace, String name) {
        return read(() -> collectorClient.get(deploymentPath(namespace, name)));
    }

    public Map<String, Object> tracking(String namespace, String name) {
        return read(() -> trackingService.getTracking(namespace, name));
    }

    public JsonNode create(JsonNode body, String requestId) {
        Map<String, Object> requestData = DeploymentValidator.validateCreate(body);
        writeNamespaceCheck((String) requestData.get("namespace"));
        String name = (String) requestData.get("name");
        String namespace = (String) requestData.get("namespace");
        return idempotentWrite(requestId, "CREATE", name, namespace, requestData,
                () -> collectorClient.post("/internal/v1/deployments", requestData));
    }

    public JsonNode patch(String namespace, String name, JsonNode body, String requestId) {
        Map<String, Object> requestData = DeploymentValidator.validateUpdate(body);
        writeNamespaceCheck(namespace);
        return idempotentWrite(requestId, "UPDATE", name, namespace, requestData,
                () -> collectorClient.patch(deploymentPath(namespace, name), requestData));
    }

    public JsonNode delete(String namespace, String name, String requestId) {
        writeNamespaceCheck(namespace);
        return idempotentWrite(requestId, "DELETE", name, namespace, Map.of(),
                () -> {
                    collectorClient.delete(deploymentPath(namespace, name));
                    return objectMapper.valueToTree(Map.of("deleted", true));
                });
    }

    private JsonNode idempotentWrite(String requestId, String action, String name, String namespace,
                                     Map<String, Object> requestData, Supplier<JsonNode> operation) {
        AuditService.Acquisition acquisition;
        try {
            acquisition = auditService.acquire(requestId, action, name, namespace,
                    properties.getDevOperator(), requestData);
        } catch (HttpErrorException ex) {
            throw ex;
        } catch (DataAccessException ex) {
            throw new HttpErrorException(503, "Unable to persist operation audit");
        }

        AuditService.AuditRow audit = acquisition.row();
        if (!acquisition.acquired()) {
            if ("SUCCESS".equals(audit.status()) && audit.resultDataJson() != null) {
                try {
                    return objectMapper.readTree(audit.resultDataJson());
                } catch (Exception ex) {
                    throw new HttpErrorException(503, "Unable to decode cached operation result");
                }
            }
            String state = "PENDING".equals(audit.status()) ? "still in progress" : "has an uncertain or failed outcome";
            throw new HttpErrorException(409, "request_id " + state + "; reconcile the operation before submitting a new request");
        }

        JsonNode result;
        try {
            result = operation.get();
        } catch (Exception ex) {
            String errorType;
            String auditStatus;
            String errorMessage;
            if (ex instanceof KubernetesUnavailableException) {
                errorType = "Unavailable";
                auditStatus = "UNKNOWN";
                errorMessage = "Kubernetes operation outcome is unknown";
            } else if (ex instanceof KubernetesRequestException kre) {
                if (kre.isOutcomeUnknown()) {
                    errorType = "OutcomeUnknown";
                } else {
                    errorType = switch (kre.getStatusCode()) {
                        case 403 -> "Forbidden";
                        case 404 -> "NotFound";
                        case 409 -> "Conflict";
                        default -> "KubernetesError";
                    };
                }
                auditStatus = kre.isOutcomeUnknown() ? "UNKNOWN" : "FAILED";
                errorMessage = kre.isOutcomeUnknown()
                        ? "Kubernetes operation outcome is unknown" : "Kubernetes operation failed";
            } else {
                errorType = "OutcomeUnknown";
                auditStatus = "UNKNOWN";
                errorMessage = "Kubernetes operation outcome is unknown";
            }

            try {
                auditService.finish(audit, auditStatus, errorType, errorMessage, null);
            } catch (DataAccessException dbEx) {
                throw new HttpErrorException(503, "Operation outcome requires reconciliation");
            }

            if (ex instanceof KubernetesRequestException kre) {
                throw new HttpErrorException(mapWriteStatus(kre.getStatusCode()),
                        "Kubernetes API request failed; inspect audit status before retrying");
            }
            if (ex instanceof KubernetesUnavailableException) {
                throw new HttpErrorException(503, "Kubernetes client could not be initialized");
            }
            if (ex instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IllegalStateException(ex);
        }

        try {
            auditService.finish(audit, "SUCCESS", null, null, result);
        } catch (DataAccessException dbEx) {
            throw new HttpErrorException(503, "Operation may have succeeded; reconcile audit before retrying");
        }
        return result;
    }

    private void writeNamespaceCheck(String namespace) {
        if (!properties.getWorkloadNamespace().equals(namespace)) {
            throw new HttpErrorException(403, "Writes are restricted to the configured workload namespace");
        }
    }

    private <T> T read(Supplier<T> supplier) {
        try {
            return supplier.get();
        } catch (KubernetesRequestException ex) {
            throw new HttpErrorException(mapWriteStatus(ex.getStatusCode()), "Kubernetes API request failed");
        } catch (KubernetesUnavailableException ex) {
            throw new HttpErrorException(503, "Kubernetes client could not be initialized");
        }
    }

    private int mapWriteStatus(int status) {
        return switch (status) {
            case 400, 401, 403, 404, 409, 422 -> status;
            default -> 503;
        };
    }

    private String deploymentPath(String namespace, String name) {
        return "/internal/v1/deployments/" + segment(namespace) + "/" + segment(name);
    }

    static String segment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
