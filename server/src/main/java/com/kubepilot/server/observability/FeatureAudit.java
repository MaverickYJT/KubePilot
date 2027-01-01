package com.kubepilot.server.observability;

import org.springframework.stereotype.Component;

import com.kubepilot.server.config.AppProperties;
import com.kubepilot.server.service.AuditService;

@Component
public class FeatureAudit {
    private final AuditService auditService;
    private final AppProperties properties;

    public FeatureAudit(AuditService auditService, AppProperties properties) {
        this.auditService = auditService;
        this.properties = properties;
    }

    public void success(String action, String resourceType, String resourceName, String namespace,
                        Object request, Object result) {
        auditService.recordAction(action, resourceType, resourceName, namespace, request, "SUCCESS",
                result, null, null, properties.getDevOperator());
    }

    public void failed(String action, String resourceType, String resourceName, String namespace,
                       Object request, String errorType, String errorMessage) {
        auditService.recordAction(action, resourceType, resourceName, namespace, request, "FAILED",
                null, errorType, errorMessage, properties.getDevOperator());
    }
}
