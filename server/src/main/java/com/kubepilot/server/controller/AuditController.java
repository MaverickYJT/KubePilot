package com.kubepilot.server.controller;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Map;

import com.kubepilot.server.api.ApiResponse;
import com.kubepilot.server.error.HttpErrorException;
import com.kubepilot.server.error.RequestValidationException;
import com.kubepilot.server.service.AuditService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/audits")
public class AuditController {
    private final AuditService auditService;

    public AuditController(AuditService auditService) {
        this.auditService = auditService;
    }

    @GetMapping
    public ApiResponse<Map<String, Object>> list(
            @RequestParam(value = "namespace", required = false) String namespace,
            @RequestParam(value = "resource_type", required = false) String resourceType,
            @RequestParam(value = "resource_name", required = false) String resourceName,
            @RequestParam(value = "operation", required = false) String operation,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "start_time", required = false) String startTime,
            @RequestParam(value = "end_time", required = false) String endTime,
            @RequestParam(value = "page", defaultValue = "1") String page,
            @RequestParam(value = "page_size", defaultValue = "20") String pageSize) {
        int pageValue = parseInt(page);
        int pageSizeValue = parseInt(pageSize);
        if (pageValue < 1 || pageSizeValue < 1 || pageSizeValue > 500) {
            throw new RequestValidationException();
        }
        return ApiResponse.success(auditService.list(namespace, resourceType, resourceName, operation, status,
                parseDate(startTime), parseDate(endTime), pageValue, pageSizeValue));
    }

    @GetMapping("/request-status")
    public ApiResponse<Map<String, Object>> requestStatus(
            @RequestParam(value = "request_id") String requestId) {
        if (requestId.length() < 1 || requestId.length() > 128) {
            throw new RequestValidationException();
        }
        Map<String, Object> result = auditService.getRequestStatus(requestId);
        if (result == null) {
            throw new HttpErrorException(404, "Request status not found");
        }
        return ApiResponse.success(result);
    }

    @GetMapping("/{audit_id}")
    public ApiResponse<Map<String, Object>> detail(@PathVariable("audit_id") String auditId) {
        long id;
        try {
            id = Long.parseLong(auditId);
        } catch (NumberFormatException ex) {
            throw new RequestValidationException();
        }
        Map<String, Object> result = auditService.getAudit(id);
        if (result == null) {
            throw new HttpErrorException(404, "Audit record not found");
        }
        return ApiResponse.success(result);
    }

    private int parseInt(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            throw new RequestValidationException();
        }
    }

    private OffsetDateTime parseDate(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value);
        } catch (DateTimeParseException ex1) {
            try {
                return LocalDateTime.parse(value).atOffset(ZoneOffset.UTC);
            } catch (DateTimeParseException ex2) {
                try {
                    return Instant.parse(value).atOffset(ZoneOffset.UTC);
                } catch (DateTimeParseException ex3) {
                    throw new RequestValidationException();
                }
            }
        }
    }
}
