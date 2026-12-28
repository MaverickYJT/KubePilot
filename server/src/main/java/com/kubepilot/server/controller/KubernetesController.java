package com.kubepilot.server.controller;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.kubepilot.server.api.ApiResponse;
import com.kubepilot.server.client.CollectorClient;
import com.kubepilot.server.error.RequestValidationException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class KubernetesController {
    private final CollectorClient collectorClient;

    public KubernetesController(CollectorClient collectorClient) {
        this.collectorClient = collectorClient;
    }

    @GetMapping("/kubernetes/cluster")
    public ApiResponse<JsonNode> cluster() {
        return ApiResponse.success(collectorClient.get("/internal/v1/cluster"));
    }

    @GetMapping("/kubernetes/nodes")
    public ApiResponse<JsonNode> nodes() {
        return ApiResponse.success(collectorClient.get("/internal/v1/nodes"));
    }

    @GetMapping("/kubernetes/pods")
    public ApiResponse<JsonNode> pods(@RequestParam(value = "namespace", required = false) String namespace,
                                      @RequestParam(value = "node_name", required = false) String nodeName,
                                      @RequestParam(value = "phase", required = false) String phase,
                                      @RequestParam(value = "limit", defaultValue = "100") String limit,
                                      @RequestParam(value = "continue_token", required = false) String continueToken) {
        int limitValue;
        try {
            limitValue = Integer.parseInt(limit);
        } catch (NumberFormatException ex) {
            throw new RequestValidationException();
        }
        if (limitValue < 1 || limitValue > 500) {
            throw new RequestValidationException();
        }
        Map<String, String> query = new LinkedHashMap<>();
        if (namespace != null) {
            query.put("namespace", namespace);
        }
        if (nodeName != null) {
            query.put("node_name", nodeName);
        }
        if (phase != null) {
            query.put("phase", phase);
        }
        query.put("limit", String.valueOf(limitValue));
        if (continueToken != null) {
            query.put("continue_token", continueToken);
        }
        return ApiResponse.success(collectorClient.get("/internal/v1/pods", query));
    }

    @GetMapping("/nodes/{name}/taints")
    public ApiResponse<JsonNode> nodeTaints(@PathVariable("name") String name) {
        String encoded = URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
        return ApiResponse.success(collectorClient.get("/internal/v1/nodes/" + encoded + "/taints"));
    }
}
