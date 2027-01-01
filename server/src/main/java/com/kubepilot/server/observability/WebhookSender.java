package com.kubepilot.server.observability;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.kubepilot.server.error.FeatureException;
import org.springframework.stereotype.Component;

@Component
public class WebhookSender {
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    public record DeliveryResult(boolean ok, int statusCode, long durationMs, String responseSnippet, String error) {
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("ok", ok);
            map.put("status_code", statusCode);
            map.put("duration_ms", durationMs);
            map.put("response_snippet", responseSnippet);
            map.put("error", error);
            return map;
        }
    }

    public void validateTarget(String url) {
        if (url == null || url.isBlank()) {
            return;
        }
        URI uri;
        try {
            uri = URI.create(url.trim());
        } catch (Exception ex) {
            throw FeatureException.badRequest("Invalid webhook URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw FeatureException.forbidden("Webhook URL must use http or https");
        }
        if (uri.getUserInfo() != null || uri.getHost() == null || uri.getHost().isBlank()) {
            throw FeatureException.badRequest("Webhook URL must not contain credentials and must have a host");
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (host.equals("metadata.google.internal") || host.equals("metadata") || host.endsWith(".internal")
                && host.startsWith("metadata")) {
            throw FeatureException.forbidden("Metadata service URLs are not allowed");
        }
        try {
            for (InetAddress address : InetAddress.getAllByName(host)) {
                byte[] bytes = address.getAddress();
                if (bytes.length == 4 && (bytes[0] & 0xff) == 169 && (bytes[1] & 0xff) == 254) {
                    throw FeatureException.forbidden("Link-local metadata addresses are not allowed");
                }
            }
        } catch (FeatureException ex) {
            throw ex;
        } catch (Exception ex) {
            throw FeatureException.badRequest("Webhook host cannot be resolved");
        }
    }

    public static String displayUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        try {
            URI uri = URI.create(raw);
            return new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), uri.getPath(), null, null).toString();
        } catch (Exception ex) {
            return "[configured]";
        }
    }

    public DeliveryResult post(String url, Map<String, String> headers, Object body, Duration timeout) {
        validateTarget(url);
        if (url == null || url.isBlank()) {
            return new DeliveryResult(false, 0, 0, "", "target URL is empty");
        }
        Duration effectiveTimeout = timeout == null ? Duration.ofSeconds(5) : timeout;
        if (effectiveTimeout.isNegative() || effectiveTimeout.toMillis() > 15000) {
            effectiveTimeout = Duration.ofSeconds(15);
        }
        long start = System.nanoTime();
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url.trim()))
                    .timeout(effectiveTimeout)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(FeatureJson.json(body), StandardCharsets.UTF_8));
            if (headers != null) {
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    String name = entry.getKey();
                    String value = entry.getValue();
                    if (name == null || !name.matches("[A-Za-z0-9-]{1,64}") || value == null
                            || value.contains("\r") || value.contains("\n")
                            || List.of("host", "content-length", "connection").contains(name.toLowerCase(Locale.ROOT))) {
                        continue;
                    }
                    builder.header(name, value);
                }
            }
            HttpResponse<String> response = httpClient.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long elapsed = (System.nanoTime() - start) / 1_000_000;
            String snippet = response.body() == null ? "" : response.body().substring(0, Math.min(2000, response.body().length()));
            int status = response.statusCode();
            return new DeliveryResult(status >= 200 && status < 300, status, elapsed, snippet,
                    status >= 200 && status < 300 ? null : "HTTP " + status);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new DeliveryResult(false, 0, (System.nanoTime() - start) / 1_000_000, "", "delivery interrupted");
        } catch (Exception ex) {
            return new DeliveryResult(false, 0, (System.nanoTime() - start) / 1_000_000, "",
                    ex.getClass().getSimpleName() + ": " + String.valueOf(ex.getMessage()).substring(0, Math.min(300, String.valueOf(ex.getMessage()).length())));
        }
    }
}
