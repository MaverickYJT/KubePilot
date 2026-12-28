package com.kubepilot.server.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kubepilot.server.config.AppProperties;
import com.kubepilot.server.error.PrometheusUnavailableException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

class PrometheusClientTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private record RunningServer(HttpServer server, String baseUrl, AtomicReference<URI> lastUri) implements AutoCloseable {
        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static RunningServer startServer(int status, String body) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<URI> lastUri = new AtomicReference<>();
        server.createContext("/", exchange -> {
            lastUri.set(exchange.getRequestURI());
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        return new RunningServer(server, baseUrl, lastUri);
    }

    private static PrometheusClient newClient(String baseUrl) {
        AppProperties properties = mock(AppProperties.class);
        when(properties.getPrometheusBaseUrl()).thenReturn(baseUrl);
        when(properties.getPrometheusConnectTimeout()).thenReturn(Duration.ofMillis(500));
        when(properties.getPrometheusReadTimeout()).thenReturn(Duration.ofSeconds(2));
        return new PrometheusClient(properties, MAPPER);
    }

    private static Map<String, List<String>> queryParams(URI uri) {
        Map<String, List<String>> params = new HashMap<>();
        String raw = uri.getRawQuery();
        if (raw == null || raw.isEmpty()) {
            return params;
        }
        for (String part : raw.split("&")) {
            int idx = part.indexOf('=');
            String key = idx >= 0 ? part.substring(0, idx) : part;
            String value = idx >= 0 ? part.substring(idx + 1) : "";
            params.computeIfAbsent(URLDecoder.decode(key, StandardCharsets.UTF_8), k -> new ArrayList<>())
                    .add(URLDecoder.decode(value, StandardCharsets.UTF_8));
        }
        return params;
    }

    private static void withBody(int status, String body, Consumer<PrometheusClient> block) throws Exception {
        try (RunningServer running = startServer(status, body)) {
            block.accept(newClient(running.baseUrl() + "/"));
        }
    }

    @Test
    void queryParsesSuccessAndEncodesQueryParameters() throws Exception {
        String body = "{\"status\":\"success\",\"data\":{\"resultType\":\"vector\",\"result\":["
                + "{\"metric\":{\"node\":\"worker-1\"},\"value\":[1700000000,\"0.25\"]}]}}";
        try (RunningServer running = startServer(200, body)) {
            PrometheusClient client = newClient(running.baseUrl() + "/");
            String promql = "sum(rate(container_cpu_usage_seconds_total{node=\"a+b 中\"}[5m]))";
            List<JsonNode> result = client.query(promql);
            assertEquals(1, result.size());
            assertEquals("worker-1", result.get(0).get("metric").get("node").asText());
            assertEquals("0.25", result.get(0).get("value").get(1).asText());

            URI uri = running.lastUri().get();
            assertNotNull(uri);
            assertEquals("/api/v1/query", uri.getPath());
            Map<String, List<String>> params = queryParams(uri);
            assertEquals(List.of(promql), params.get("query"));
            assertFalse(params.containsKey("time"));
        }
    }

    @Test
    void querySupportsOptionalAtTimeParameterAndMissingMetricField() throws Exception {
        String body = "{\"status\":\"success\",\"data\":{\"result\":[{\"value\":[1700000000,\"1\"]}]}}";
        try (RunningServer running = startServer(200, body)) {
            PrometheusClient client = newClient(running.baseUrl());
            OffsetDateTime at = OffsetDateTime.of(2026, 12, 28, 10, 0, 0, 0, ZoneOffset.ofHours(8));
            List<JsonNode> result = client.query("up", at);
            assertEquals(1, result.size());
            Map<String, List<String>> params = queryParams(running.lastUri().get());
            assertEquals(List.of("up"), params.get("query"));
            assertNotNull(params.get("time"));
            assertEquals(at.toInstant(), OffsetDateTime.parse(params.get("time").get(0)).toInstant());
        }
    }

    @Test
    void queryRangeParsesSuccessAndPassesEpochSecondsAndStep() throws Exception {
        String body = "{\"status\":\"success\",\"data\":{\"resultType\":\"matrix\",\"result\":["
                + "{\"metric\":{\"pod\":\"web-1\"},\"values\":[[1700000000,\"1.5\"],[1700000030,\"2.5\"]]}]}}";
        try (RunningServer running = startServer(200, body)) {
            PrometheusClient client = newClient(running.baseUrl());
            OffsetDateTime start = OffsetDateTime.ofInstant(Instant.ofEpochSecond(1700000000, 500_000_000), ZoneOffset.UTC);
            OffsetDateTime end = OffsetDateTime.ofInstant(Instant.ofEpochSecond(1700003600), ZoneOffset.UTC);
            List<JsonNode> result = client.queryRange("rate(x[5m])", start, end, 30);
            assertEquals(1, result.size());
            assertEquals(2, result.get(0).get("values").size());

            Map<String, List<String>> params = queryParams(running.lastUri().get());
            assertEquals("/api/v1/query_range", running.lastUri().get().getPath());
            assertEquals(List.of("rate(x[5m])"), params.get("query"));
            assertEquals(1700000000.5, Double.parseDouble(params.get("start").get(0)), 1e-6);
            assertEquals(1700003600.0, Double.parseDouble(params.get("end").get(0)), 1e-6);
            assertEquals(List.of("30"), params.get("step"));
        }
    }

    @Test
    void queryAndQueryRangeAcceptEmptyResultAndEmptyValues() throws Exception {
        withBody(200, "{\"status\":\"success\",\"data\":{\"resultType\":\"vector\",\"result\":[]}}", client -> {
            assertEquals(List.of(), client.query("up"));
        });
        withBody(200, "{\"status\":\"success\",\"data\":{\"result\":[{\"metric\":{},\"values\":[]}]}}", client -> {
            List<JsonNode> result = client.queryRange("up", OffsetDateTime.now(), OffsetDateTime.now().plusMinutes(5), 30);
            assertEquals(1, result.size());
        });
    }

    @Test
    void queryRejectsHttpErrorsAndInvalidPayloads() throws Exception {
        List<String> payloads = List.of(
                "internal host secret",
                "not json",
                "[]",
                "{\"status\":\"error\",\"error\":\"secret\"}",
                "{\"status\":1,\"data\":{\"result\":[]}}",
                "{\"status\":\"success\"}",
                "{\"status\":\"success\",\"data\":null}",
                "{\"status\":\"success\",\"data\":[]}",
                "{\"status\":\"success\",\"data\":{\"result\":\"invalid\"}}",
                "{\"status\":\"success\",\"data\":{\"result\":[1]}}",
                "{\"status\":\"success\",\"data\":{\"result\":[{\"metric\":null,\"value\":[1700000000,\"1\"]}]}}",
                "{\"status\":\"success\",\"data\":{\"result\":[{\"metric\":\"bad\",\"value\":[1700000000,\"1\"]}]}}",
                "{\"status\":\"success\",\"data\":{\"result\":[{\"metric\":{},\"value\":[1700000000]}]}}",
                "{\"status\":\"success\",\"data\":{\"result\":[{\"metric\":{},\"value\":[1700000000,\"1\",2]}]}}",
                "{\"status\":\"success\",\"data\":{\"result\":[{\"metric\":{},\"value\":\"bad\"}]}}"
        );
        for (String body : payloads) {
            withBody(200, body, client ->
                    assertThrows(PrometheusUnavailableException.class, () -> client.query("up")));
        }
        try (RunningServer running = startServer(503, "internal host secret")) {
            PrometheusClient client = newClient(running.baseUrl());
            PrometheusUnavailableException ex = assertThrows(PrometheusUnavailableException.class, () -> client.query("up"));
            assertFalse(ex.getMessage().contains("secret"));
            assertFalse(ex.getMessage().contains("127.0.0.1"));
        }
    }

    @Test
    void queryRangeRejectsInvalidValuesStructureAndNullMetric() throws Exception {
        List<String> results = List.of(
                "{\"metric\":{},\"values\":null}",
                "{\"metric\":{},\"values\":\"bad\"}",
                "{\"metric\":{}}",
                "{\"metric\":{},\"values\":[[1]]}",
                "{\"metric\":{},\"values\":[[1,2,3]]}",
                "{\"metric\":{},\"values\":[\"not-array\"]}",
                "{\"metric\":null,\"values\":[[1700000000,\"1\"]]}"
        );
        for (String item : results) {
            String body = "{\"status\":\"success\",\"data\":{\"result\":[" + item + "]}}";
            withBody(200, body, client -> assertThrows(PrometheusUnavailableException.class,
                    () -> client.queryRange("up", OffsetDateTime.now().minusMinutes(5), OffsetDateTime.now(), 30)));
        }
    }

    @Test
    void connectionRefusedThrowsPrometheusUnavailable() throws Exception {
        String baseUrl;
        try (RunningServer running = startServer(200, "{}")) {
            baseUrl = running.baseUrl();
            running.server().stop(0);
        }
        PrometheusClient client = newClient(baseUrl);
        PrometheusUnavailableException queryEx = assertThrows(PrometheusUnavailableException.class, () -> client.query("up"));
        assertEquals("Monitoring data source is unavailable", queryEx.getMessage());
        assertThrows(PrometheusUnavailableException.class,
                () -> client.queryRange("up", OffsetDateTime.now().minusMinutes(5), OffsetDateTime.now(), 30));
    }
}
