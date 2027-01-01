package com.kubepilot.server.observability;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.kubepilot.server.error.FeatureException;

public final class FeatureJson {
    public static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private FeatureJson() {
    }

    public static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalArgumentException("JSON serialization failed", ex);
        }
    }

    public static Map<String, Object> map(String raw) {
        if (raw == null || raw.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return MAPPER.readValue(raw, new TypeReference<LinkedHashMap<String, Object>>() { });
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    public static List<Object> list(String raw) {
        if (raw == null || raw.isBlank()) {
            return new ArrayList<>();
        }
        try {
            return MAPPER.readValue(raw, new TypeReference<ArrayList<Object>>() { });
        } catch (Exception ex) {
            return new ArrayList<>();
        }
    }

    public static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((key, item) -> copy.put(String.valueOf(key), item));
            return copy;
        }
        if (value instanceof JsonNode node && node.isObject()) {
            return MAPPER.convertValue(node, new TypeReference<LinkedHashMap<String, Object>>() { });
        }
        return new LinkedHashMap<>();
    }

    public static List<Object> asList(Object value) {
        if (value instanceof List<?> list) {
            return new ArrayList<>(list);
        }
        if (value instanceof JsonNode node && node.isArray()) {
            List<Object> result = new ArrayList<>();
            node.forEach(result::add);
            return result;
        }
        return new ArrayList<>();
    }

    public static List<String> stringList(Object value) {
        List<String> result = new ArrayList<>();
        for (Object item : asList(value)) {
            if (item != null && !String.valueOf(item).isBlank()) {
                result.add(String.valueOf(item));
            }
        }
        return result;
    }

    public static String string(Object value, String fallback) {
        return value == null ? fallback : String.valueOf(value);
    }

    public static int integer(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value != null) {
            try {
                return Integer.parseInt(String.valueOf(value));
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }

    public static long longValue(Object value, long fallback) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value != null) {
            try {
                return Long.parseLong(String.valueOf(value));
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }

    public static boolean bool(Object value, boolean fallback) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value != null) {
            return Boolean.parseBoolean(String.valueOf(value));
        }
        return fallback;
    }

    public static String digest(Object value) {
        try {
            StringBuilder out = new StringBuilder();
            canonical(value, out);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(out.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static void canonical(Object value, StringBuilder out) {
        if (value instanceof JsonNode node) {
            canonical(MAPPER.convertValue(node, Object.class), out);
        } else if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((k, v) -> sorted.put(String.valueOf(k), v));
            out.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> entry : sorted.entrySet()) {
                if (!first) out.append(',');
                first = false;
                out.append(json(entry.getKey())).append(':');
                canonical(entry.getValue(), out);
            }
            out.append('}');
        } else if (value instanceof Iterable<?> iterable) {
            out.append('[');
            boolean first = true;
            for (Object item : iterable) {
                if (!first) out.append(',');
                first = false;
                canonical(item, out);
            }
            out.append(']');
        } else {
            out.append(json(value));
        }
    }

    public static String iso(Long epochMillis) {
        return epochMillis == null ? null : DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
                OffsetDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC));
    }

    public static Long epochMillis(Object value) {
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        if (value instanceof Number number) {
            long raw = number.longValue();
            return Math.abs(raw) < 100_000_000_000L ? raw * 1000L : raw;
        }
        String text = String.valueOf(value).trim();
        try {
            if (text.matches("-?\\d+(\\.\\d+)?")) {
                double numeric = Double.parseDouble(text);
                long raw = (long) numeric;
                return Math.abs(raw) < 100_000_000_000L ? (long) (numeric * 1000) : raw;
            }
            return Instant.parse(text).toEpochMilli();
        } catch (Exception ex) {
            try {
                return OffsetDateTime.parse(text).toInstant().toEpochMilli();
            } catch (Exception ignored) {
                throw FeatureException.badRequest("Invalid time value: " + text);
            }
        }
    }

    public static String promQuote(String value) {
        return json(value == null ? "" : value);
    }

    public static String labelMatchers(Map<String, String> labels) {
        List<String> parts = new ArrayList<>();
        if (labels != null) {
            for (Map.Entry<String, String> entry : labels.entrySet()) {
                String key = entry.getKey();
                if (key == null || !key.matches("[a-zA-Z_][a-zA-Z0-9_]*")) {
                    throw FeatureException.badRequest("Invalid Prometheus label name");
                }
                parts.add(key + "=" + promQuote(entry.getValue()));
            }
        }
        return String.join(",", parts);
    }

    public static String braces(Map<String, String> labels) {
        String inner = labelMatchers(labels);
        return inner.isEmpty() ? "" : "{" + inner + "}";
    }

    public static String k8sName(String raw) {
        String value = raw == null ? "" : raw.toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[^a-z0-9.-]", "-").replaceAll("^[^a-z0-9]+|[^a-z0-9]+$", "");
        if (value.length() > 60) {
            value = value.substring(0, 60).replaceAll("[^a-z0-9]+$", "");
        }
        return value.isEmpty() ? "resource" : value;
    }

    public static Map<String, Object> redactedMap(Map<String, Object> source) {
        Object sanitized = sanitize(source);
        return sanitized instanceof Map<?, ?> ? asMap(sanitized) : new LinkedHashMap<>();
    }

    public static Object sanitize(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            map.forEach((k, v) -> {
                String key = String.valueOf(k).toLowerCase(java.util.Locale.ROOT);
                boolean secret = key.contains("password") || key.contains("token") || key.contains("secret")
                        || key.contains("authorization") || key.contains("api_key") || key.contains("apikey")
                        || key.contains("credential") || key.contains("private");
                out.put(String.valueOf(k), secret ? "[REDACTED]" : sanitize(v));
            });
            return out;
        }
        if (value instanceof Iterable<?> iterable) {
            List<Object> out = new ArrayList<>();
            iterable.forEach(item -> out.add(sanitize(item)));
            return out;
        }
        return value;
    }
}
