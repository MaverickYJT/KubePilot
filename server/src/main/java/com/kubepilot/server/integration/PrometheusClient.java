package com.kubepilot.server.integration;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kubepilot.server.config.AppProperties;
import com.kubepilot.server.error.PrometheusUnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class PrometheusClient {
    private static final Logger log = LoggerFactory.getLogger(PrometheusClient.class);
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final String baseUrl;
    private final Duration readTimeout;

    public PrometheusClient(AppProperties properties, ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        String base = properties.getPrometheusBaseUrl();
        while (base != null && base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        this.baseUrl = base == null ? "" : base;
        Duration connectTimeout = properties.getPrometheusConnectTimeout();
        if (connectTimeout == null || connectTimeout.isZero() || connectTimeout.isNegative()) {
            connectTimeout = Duration.ofSeconds(2);
        }
        Duration read = properties.getPrometheusReadTimeout();
        if (read == null || read.isZero() || read.isNegative()) {
            read = Duration.ofSeconds(8);
        }
        this.readTimeout = read;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    public List<JsonNode> query(String promql) {
        return query(promql, null);
    }

    public List<JsonNode> query(String promql, OffsetDateTime at) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("query", promql);
        if (at != null) {
            params.put("time", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(at));
        }
        JsonNode result = execute("/api/v1/query", params);
        for (JsonNode item : result) {
            validateItem(item);
            JsonNode value = item.get("value");
            if (value == null || !value.isArray() || value.size() != 2) {
                throw new PrometheusUnavailableException();
            }
        }
        return toList(result);
    }

    public List<JsonNode> queryRange(String promql, OffsetDateTime start, OffsetDateTime end, long step) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("query", promql);
        params.put("start", epochSeconds(start));
        params.put("end", epochSeconds(end));
        params.put("step", Long.toString(step));
        JsonNode result = execute("/api/v1/query_range", params);
        for (JsonNode item : result) {
            validateItem(item);
            JsonNode values = item.get("values");
            if (values == null || !values.isArray()) {
                throw new PrometheusUnavailableException();
            }
            for (JsonNode point : values) {
                if (point == null || !point.isArray() || point.size() != 2) {
                    throw new PrometheusUnavailableException();
                }
            }
        }
        return toList(result);
    }

    public JsonNode getData(String path, Map<String, String> params) {
        return executeData(path, params);
    }

    private JsonNode execute(String path, Map<String, String> params) {
        JsonNode data = executeData(path, params);
        JsonNode result = data.get("result");
        if (result == null || !result.isArray()) {
            throw new PrometheusUnavailableException();
        }
        return result;
    }

    private JsonNode executeData(String path, Map<String, String> params) {
        String fullUrl = baseUrl + path + "?" + encodeQuery(params);
        HttpRequest request = HttpRequest.newBuilder(URI.create(fullUrl))
                .timeout(readTimeout)
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new PrometheusUnavailableException(ex);
        } catch (IOException ex) {
            throw new PrometheusUnavailableException(ex);
        }

        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            log.warn("prometheus request failed, url={}, status={}, body={}", baseUrl + path, status, abbreviate(response.body()));
            throw new PrometheusUnavailableException();
        }
        JsonNode payload;
        try {
            payload = objectMapper.readTree(response.body());
        } catch (IOException | RuntimeException ex) {
            throw new PrometheusUnavailableException(ex);
        }
        if (payload == null || !payload.isObject()) {
            throw new PrometheusUnavailableException();
        }
        JsonNode statusNode = payload.get("status");
        if (statusNode == null || !statusNode.isTextual() || !"success".equals(statusNode.asText())) {
            throw new PrometheusUnavailableException();
        }
        JsonNode data = payload.get("data");
        if (data == null || !data.isObject()) {
            throw new PrometheusUnavailableException();
        }
        return data;
    }

    private void validateItem(JsonNode item) {
        if (item == null || !item.isObject()) {
            throw new PrometheusUnavailableException();
        }
        JsonNode metric = item.has("metric") ? item.get("metric") : objectMapper.createObjectNode();
        if (metric == null || !metric.isObject()) {
            throw new PrometheusUnavailableException();
        }
    }

    private static List<JsonNode> toList(JsonNode result) {
        List<JsonNode> items = new ArrayList<>(result.size());
        for (JsonNode item : result) {
            items.add(item);
        }
        return items;
    }

    private static String epochSeconds(OffsetDateTime time) {
        BigDecimal seconds = BigDecimal.valueOf(time.toEpochSecond())
                .add(BigDecimal.valueOf(time.getNano(), 9))
                .stripTrailingZeros();
        return seconds.toPlainString();
    }

    private static String encodeQuery(Map<String, String> query) {
        StringJoiner joiner = new StringJoiner("&");
        query.forEach((key, value) -> {
            if (key != null && value != null) {
                joiner.add(encode(key) + "=" + encode(value));
            }
        });
        return joiner.toString();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= 300 ? text : text.substring(0, 300);
    }
}
