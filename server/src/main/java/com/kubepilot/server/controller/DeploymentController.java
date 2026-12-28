package com.kubepilot.server.controller;

import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.kubepilot.server.api.ApiResponse;
import com.kubepilot.server.error.RequestValidationException;
import com.kubepilot.server.service.DeploymentService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/deployments")
public class DeploymentController {
    private final DeploymentService deploymentService;

    public DeploymentController(DeploymentService deploymentService) {
        this.deploymentService = deploymentService;
    }

    @GetMapping
    public ApiResponse<JsonNode> list(@RequestParam(value = "namespace", required = false) String namespace,
                                      @RequestParam(value = "name", required = false) String name,
                                      @RequestParam(value = "label_selector", required = false) String labelSelector) {
        checkOptionalLength(namespace, 1, 63);
        checkOptionalLength(name, 1, 253);
        return ApiResponse.success(deploymentService.list(namespace, name, labelSelector));
    }

    @GetMapping("/{namespace}/{name}/tracking")
    public ApiResponse<Map<String, Object>> tracking(@PathVariable("namespace") String namespace,
                                                     @PathVariable("name") String name) {
        return ApiResponse.success(deploymentService.tracking(namespace, name));
    }

    @GetMapping("/{namespace}/{name}")
    public ApiResponse<JsonNode> get(@PathVariable("namespace") String namespace,
                                     @PathVariable("name") String name) {
        return ApiResponse.success(deploymentService.get(namespace, name));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<JsonNode>> create(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) JsonNode body) {
        checkIdempotencyKey(idempotencyKey);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.success(deploymentService.create(body, idempotencyKey)));
    }

    @PatchMapping("/{namespace}/{name}")
    public ApiResponse<JsonNode> patch(
            @PathVariable("namespace") String namespace,
            @PathVariable("name") String name,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) JsonNode body) {
        checkIdempotencyKey(idempotencyKey);
        return ApiResponse.success(deploymentService.patch(namespace, name, body, idempotencyKey));
    }

    @DeleteMapping("/{namespace}/{name}")
    public ApiResponse<JsonNode> delete(
            @PathVariable("namespace") String namespace,
            @PathVariable("name") String name,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        checkIdempotencyKey(idempotencyKey);
        return ApiResponse.success(deploymentService.delete(namespace, name, idempotencyKey));
    }

    private void checkIdempotencyKey(String value) {
        if (value == null || value.length() < 1 || value.length() > 128) {
            throw new RequestValidationException();
        }
    }

    private void checkOptionalLength(String value, int min, int max) {
        if (value != null && (value.length() < min || value.length() > max)) {
            throw new RequestValidationException();
        }
    }
}
