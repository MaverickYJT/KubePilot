package com.kubepilot.server.f3;

import java.util.Map;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.kubepilot.server.api.ApiResponse;

@RestController
@RequestMapping("/api/v1/event-alerts")
public class EventAlertController {
    private final EventAlertService service;

    public EventAlertController(EventAlertService service) {
        this.service = service;
    }

    @GetMapping("/rules")
    public ApiResponse<Map<String, Object>> listRules(@RequestParam Map<String, String> params) {
        return ApiResponse.success(service.listRules(params));
    }

    @PostMapping("/rules")
    public ApiResponse<Map<String, Object>> createRule(@RequestBody Map<String, Object> body) {
        return ApiResponse.success(service.createRule(body));
    }

    @GetMapping("/rules/{id}")
    public ApiResponse<Map<String, Object>> getRule(@PathVariable long id) {
        return ApiResponse.success(service.getRule(id));
    }

    @PutMapping("/rules/{id}")
    public ApiResponse<Map<String, Object>> updateRule(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.success(service.updateRule(id, body));
    }

    @DeleteMapping("/rules/{id}")
    public ApiResponse<Map<String, Object>> deleteRule(@PathVariable long id) {
        return ApiResponse.success(service.deleteRule(id));
    }

    @PostMapping("/rules/{id}/enable")
    public ApiResponse<Map<String, Object>> enableRule(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.success(service.enableRule(id, body));
    }

    @PostMapping("/rules/{id}/silence")
    public ApiResponse<Map<String, Object>> silenceRule(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.success(service.silenceRule(id, body));
    }

    @PostMapping("/rules/test")
    public ApiResponse<Map<String, Object>> testRule(@RequestBody Map<String, Object> body) {
        return ApiResponse.success(service.testRule(body));
    }

    @GetMapping("/alerts")
    public ApiResponse<Map<String, Object>> listAlerts(@RequestParam Map<String, String> params) {
        return ApiResponse.success(service.listAlerts(params));
    }

    @GetMapping("/alerts/{id}")
    public ApiResponse<Map<String, Object>> getAlert(@PathVariable long id) {
        return ApiResponse.success(service.getAlert(id));
    }

    @PostMapping("/alerts/{id}/ack")
    public ApiResponse<Map<String, Object>> ackAlert(@PathVariable long id, @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.success(service.ackAlert(id, body));
    }

    @PostMapping("/alerts/{id}/resolve")
    public ApiResponse<Map<String, Object>> resolveAlert(@PathVariable long id) {
        return ApiResponse.success(service.resolveAlert(id));
    }

    @PostMapping("/evaluate")
    public ApiResponse<Map<String, Object>> evaluate() {
        return ApiResponse.success(service.evaluateNow());
    }
}
