package com.kubepilot.server.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import com.kubepilot.server.api.ApiResponse;
import com.kubepilot.server.service.AuditService;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/health")
public class HealthController {
    private final AuditService auditService;
    private final RedisConnectionFactory redisConnectionFactory;

    public HealthController(AuditService auditService, RedisConnectionFactory redisConnectionFactory) {
        this.auditService = auditService;
        this.redisConnectionFactory = redisConnectionFactory;
    }

    @GetMapping("/live")
    public ApiResponse<Map<String, Object>> live() {
        return ApiResponse.success(Map.of("status", "ok"));
    }

    @GetMapping("/ready")
    public ResponseEntity<?> ready() {
        boolean dbReady = true;
        try {
            auditService.checkDatabase();
        } catch (Exception ex) {
            dbReady = false;
        }

        boolean redisReady = true;
        try (RedisConnection connection = redisConnectionFactory.getConnection()) {
            connection.ping();
        } catch (Exception ex) {
            redisReady = false;
        }

        Map<String, Object> dependencies = new LinkedHashMap<>();
        dependencies.put("database", Map.of("status", dbReady ? "ready" : "error"));
        dependencies.put("redis", Map.of("status", redisReady ? "ready" : "error"));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", dbReady && redisReady ? "ready" : "not_ready");
        data.put("dependencies", dependencies);

        if (dbReady && redisReady) {
            return ResponseEntity.ok(ApiResponse.success(data));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "readiness_check_failed");
        body.put("message", "One or more dependencies are unavailable");
        body.put("data", data);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body);
    }
}
