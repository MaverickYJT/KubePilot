package com.kubepilot.server.client;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.StringJoiner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kubepilot.server.config.AppProperties;
import com.kubepilot.server.error.KubernetesRequestException;
import com.kubepilot.server.error.KubernetesUnavailableException;
import org.springframework.stereotype.Component;

@Component
public class CollectorClient {
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final String baseUrl;
    private final long readTimeoutMillis;

    public CollectorClient(AppProperties properties, ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        String base = properties.getCollectorBaseUrl();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        this.baseUrl = base;
        this.readTimeoutMillis = Math.max(1000, properties.getCollectorReadTimeout().toMillis());
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(properties.getCollectorConnectTimeout())
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    public JsonNode get(String path) {
        return get(path, Map.of());
    }

    public JsonNode get(String path, Map<String, String> query) {
        return exchange("GET", path, query, null);
    }

    public JsonNode post(String path, Object body) {
        return exchange("POST", path, Map.of(), body);
    }

    public JsonNode patch(String path, Object body) {
        return exchange("PATCH", path, Map.of(), body);
    }

    public JsonNode put(String path, Object body) {
        return exchange("PUT", path, Map.of(), body);
    }

    public JsonNode delete(String path) {
        return exchange("DELETE", path, Map.of(), null);
    }

    public JsonNode delete(String path, Object body) {
        return exchange("DELETE", path, Map.of(), body);
    }

    private JsonNode exchange(String method, String path, Map<String, String> query, Object body) {
        String fullUrl = baseUrl + path + encodeQuery(query);
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(fullUrl))
                .timeout(java.time.Duration.ofMillis(readTimeoutMillis))
                .header("Accept", "application/json");

        try {
            if (body != null) {
                byte[] json = objectMapper.writeValueAsBytes(body);
                builder.header("Content-Type", "application/json")
                        .method(method, HttpRequest.BodyPublishers.ofByteArray(json));
            } else {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException("Failed to serialize collector request", ex);
        }

        HttpResponse<String> response;
        try {
            response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new KubernetesRequestException(502, true);
        } catch (IOException ex) {
            throw new KubernetesRequestException(502, true);
        }

        int status = response.statusCode();
        String responseBody = response.body();
        if (status >= 200 && status < 300) {
            try {
                if (responseBody == null || responseBody.isBlank()) {
                    return objectMapper.createObjectNode();
                }
                return objectMapper.readTree(responseBody);
            } catch (IOException ex) {
                throw new KubernetesRequestException(502, true);
            }
        }

        String code = null;
        int statusCode = status;
        boolean outcomeUnknown = status >= 500;
        try {
            JsonNode parsed = objectMapper.readTree(responseBody);
            if (parsed != null && parsed.isObject()) {
                if (parsed.hasNonNull("code")) {
                    code = parsed.get("code").asText();
                }
                if (parsed.hasNonNull("status_code") && parsed.get("status_code").canConvertToInt()) {
                    statusCode = parsed.get("status_code").asInt();
                }
                if (parsed.hasNonNull("outcome_unknown")) {
                    outcomeUnknown = parsed.get("outcome_unknown").asBoolean();
                }
            }
        } catch (Exception ignored) {
            // 非 JSON 错误响应按网络/网关异常处理。
        }
        if ("kubernetes_unavailable".equals(code)) {
            throw new KubernetesUnavailableException();
        }
        if (statusCode < 100 || statusCode > 599) {
            statusCode = status;
        }
        throw new KubernetesRequestException(statusCode, outcomeUnknown);
    }

    private String encodeQuery(Map<String, String> query) {
        if (query == null || query.isEmpty()) {
            return "";
        }
        StringJoiner joiner = new StringJoiner("&");
        query.forEach((key, value) -> {
            if (key != null && value != null) {
                joiner.add(encode(key) + "=" + encode(value));
            }
        });
        String result = joiner.toString();
        return result.isEmpty() ? "" : "?" + result;
    }

    private String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
