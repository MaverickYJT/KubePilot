package com.kubepilot.server.controller;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Map;

import com.kubepilot.server.api.ApiResponse;
import com.kubepilot.server.error.RequestValidationException;
import com.kubepilot.server.service.MonitoringService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/monitoring")
public class MonitoringController {
    private final MonitoringService monitoringService;

    public MonitoringController(MonitoringService monitoringService) {
        this.monitoringService = monitoringService;
    }

    @GetMapping("/cluster/overview")
    public ApiResponse<Map<String, Object>> clusterOverview() {
        return ApiResponse.success(monitoringService.clusterOverview());
    }

    @GetMapping("/nodes/{node_name}")
    public ApiResponse<Map<String, Object>> nodeMonitoring(@PathVariable("node_name") String nodeName) {
        return ApiResponse.success(monitoringService.nodeMonitoring(nodeName));
    }

    @GetMapping("/pods/{namespace}/{pod_name}")
    public ApiResponse<Map<String, Object>> podMonitoring(
            @PathVariable("namespace") String namespace,
            @PathVariable("pod_name") String podName) {
        return ApiResponse.success(monitoringService.podMonitoring(namespace, podName));
    }

    @GetMapping("/deployments/{namespace}/{deployment_name}")
    public ApiResponse<Map<String, Object>> deploymentMonitoring(
            @PathVariable("namespace") String namespace,
            @PathVariable("deployment_name") String deploymentName) {
        return ApiResponse.success(monitoringService.deploymentMonitoring(namespace, deploymentName));
    }

    @GetMapping("/query")
    public ApiResponse<Map<String, Object>> query(
            @RequestParam("metric") String metric,
            @RequestParam("start") String start,
            @RequestParam("end") String end,
            @RequestParam(value = "step", defaultValue = "30") String step,
            @RequestParam(value = "namespace", required = false) String namespace,
            @RequestParam(value = "node", required = false) String node,
            @RequestParam(value = "pod", required = false) String pod,
            @RequestParam(value = "deployment", required = false) String deployment) {
        long stepSeconds = parseStep(step);
        validateOptionalLength(namespace, 63);
        validateOptionalLength(node, 253);
        validateOptionalLength(pod, 253);
        validateOptionalLength(deployment, 253);

        OffsetDateTime startDateTime = parseDateTime(start);
        OffsetDateTime endDateTime = parseDateTime(end);
        return ApiResponse.success(monitoringService.queryHistory(
                metric, startDateTime, endDateTime, stepSeconds, namespace, node, pod, deployment));
    }

    private static long parseStep(String step) {
        long value;
        try {
            value = Long.parseLong(step == null ? "" : step.trim());
        } catch (NumberFormatException ex) {
            throw new RequestValidationException();
        }
        if (value < 30 || value > 3600) {
            throw new RequestValidationException();
        }
        return value;
    }

    private static void validateOptionalLength(String value, int maxLength) {
        if (value != null && (value.isEmpty() || value.length() > maxLength)) {
            throw new RequestValidationException();
        }
    }

    private static OffsetDateTime parseDateTime(String raw) {
        if (raw == null || raw.isEmpty()) {
            throw new RequestValidationException();
        }
        try {
            return OffsetDateTime.parse(raw);
        } catch (DateTimeParseException ignored) {
            // 无时区偏移量时按 LocalDateTime 解析，并返回 null 表示无时区
        }
        try {
            LocalDateTime.parse(raw, DateTimeFormatter.ISO_LOCAL_DATE_TIME);
            return null;
        } catch (DateTimeParseException ex) {
            throw new RequestValidationException();
        }
    }
}
