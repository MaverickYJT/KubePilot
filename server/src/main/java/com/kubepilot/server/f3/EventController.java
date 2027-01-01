package com.kubepilot.server.f3;

import java.util.Map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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
@RequestMapping("/api/v1/events")
public class EventController {
    private final EventCenterService service;

    public EventController(EventCenterService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<Map<String, Object>> list(@RequestParam Map<String, String> params) {
        return ApiResponse.success(service.listEvents(params));
    }

    @GetMapping("/summary")
    public ApiResponse<Map<String, Object>> summary(@RequestParam Map<String, String> params) {
        return ApiResponse.success(service.summary(params));
    }

    @GetMapping("/export")
    public ResponseEntity<byte[]> export(@RequestParam Map<String, String> params) {
        EventCenterService.ExportPayload payload = service.export(params);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + payload.filename() + "\"")
                .contentType(MediaType.parseMediaType(payload.contentType()))
                .body(payload.bytes());
    }

    @GetMapping("/categories")
    public ApiResponse<Map<String, Object>> categories() {
        return ApiResponse.success(service.categories());
    }

    @GetMapping("/retention")
    public ApiResponse<Map<String, Object>> retention() {
        return ApiResponse.success(service.retentionDetail());
    }

    @PutMapping("/retention")
    public ApiResponse<Map<String, Object>> updateRetention(@RequestBody Map<String, Object> body) {
        return ApiResponse.success(service.updateRetention(body));
    }

    @PostMapping("/retention/cleanup")
    public ApiResponse<Map<String, Object>> cleanup() {
        return ApiResponse.success(service.cleanupManual());
    }

    @GetMapping("/collector/status")
    public ApiResponse<Map<String, Object>> collectorStatus() {
        return ApiResponse.success(service.collectorStatus());
    }

    @PostMapping("/collector/sync")
    public ApiResponse<Map<String, Object>> sync() {
        return ApiResponse.success(service.syncManual());
    }

    @PostMapping("/collector/resync")
    public ApiResponse<Map<String, Object>> resync() {
        return ApiResponse.success(service.resyncManual());
    }

    @GetMapping({"/detail/{id}", "/{id}"})
    public ApiResponse<Map<String, Object>> detail(@PathVariable long id) {
        return ApiResponse.success(service.getEvent(id));
    }
}
