package com.kubepilot.server.f1;

import java.util.Map;

import com.kubepilot.server.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/component-monitoring")
public class ComponentMonitoringController {
    private final ComponentMonitoringService service;

    public ComponentMonitoringController(ComponentMonitoringService service) {
        this.service = service;
    }

    @GetMapping("/components")
    public ApiResponse<Map<String, Object>> components() {
        return ApiResponse.success(service.components());
    }

    @GetMapping("/components/{componentType}/instances")
    public ApiResponse<Map<String, Object>> instances(@PathVariable("componentType") String componentType) {
        return ApiResponse.success(service.instances(componentType));
    }

    @GetMapping("/metrics/query")
    public ApiResponse<Map<String, Object>> queryMetrics(@RequestParam Map<String, String> params) {
        return ApiResponse.success(service.queryMetrics(params));
    }

    @GetMapping("/prometheus/status")
    public ApiResponse<Map<String, Object>> prometheusStatus() {
        return ApiResponse.success(service.prometheusStatus());
    }
}
