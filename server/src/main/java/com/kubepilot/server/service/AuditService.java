package com.kubepilot.server.service;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kubepilot.server.error.HttpErrorException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class AuditService {
    public static final String RESOURCE_TYPE = "deployment";
    private static final List<String> SENSITIVE_MARKERS = List.of(
            "token", "password", "secret", "certificate", "private_key", "kubeconfig",
            "api_key", "apikey", "access_key", "credential", "authorization");

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private volatile Boolean postgres;

    public AuditService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    public record AuditRow(
            long id,
            String action,
            String resourceType,
            String resourceName,
            String namespace,
            String operator,
            String status,
            String requestDataJson,
            String requestId,
            String requestFingerprint,
            String resultDataJson,
            String errorType,
            String errorMessage,
            OffsetDateTime createdAt,
            OffsetDateTime finishedAt) {
    }

    public record Acquisition(AuditRow row, boolean acquired) {
    }

    public Acquisition acquire(String requestId, String action, String resourceName, String namespace,
                               String operator, Map<String, Object> requestData) {
        String fingerprint = fingerprint(action, resourceName, namespace, operator, requestData);
        String sanitizedJson = toJson(sanitize(requestData));
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        String placeholder = jsonPlaceholder();

        try {
            jdbcTemplate.update(connection -> {
                String sql = "INSERT INTO operation_audits (action, resource_type, resource_name, namespace, operator, "
                        + "status, request_data, request_id, request_fingerprint, created_at, updated_at) "
                        + "VALUES (?,?,?,?,?,?," + placeholder + ",?,?,?,?)";
                PreparedStatement ps = connection.prepareStatement(sql);
                ps.setString(1, action);
                ps.setString(2, RESOURCE_TYPE);
                ps.setString(3, resourceName);
                ps.setString(4, namespace);
                ps.setString(5, operator);
                ps.setString(6, "PENDING");
                ps.setString(7, sanitizedJson);
                ps.setString(8, requestId);
                ps.setString(9, fingerprint);
                ps.setObject(10, now);
                ps.setObject(11, now);
                return ps;
            });
            return new Acquisition(findByRequestId(requestId), true);
        } catch (DataIntegrityViolationException ex) {
            AuditRow existing = findByRequestId(requestId);
            if (existing == null) {
                throw ex;
            }
            if (!fingerprint.equals(existing.requestFingerprint())) {
                throw new HttpErrorException(409, "request_id is already associated with a different request");
            }
            return new Acquisition(existing, false);
        }
    }

    public void finish(AuditRow row, String status, String errorType, String errorMessage, Object resultData) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        String resultJson = resultData == null ? null : (resultData instanceof String s ? s : toJson(resultData));
        String placeholder = jsonPlaceholder();
        String sql = "UPDATE operation_audits SET status = ?, error_type = ?, error_message = ?, result_data = "
                + placeholder + ", finished_at = ?, updated_at = ? WHERE id = ?";
        jdbcTemplate.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(sql);
            ps.setString(1, status);
            ps.setString(2, errorType);
            ps.setString(3, errorMessage);
            if (resultJson == null) {
                ps.setNull(4, Types.VARCHAR);
            } else {
                ps.setString(4, resultJson);
            }
            ps.setObject(5, now);
            ps.setObject(6, now);
            ps.setLong(7, row.id());
            return ps;
        });
    }

    public Map<String, Object> list(String namespace, String resourceType, String resourceName, String operation,
                                   String status, OffsetDateTime startTime, OffsetDateTime endTime, int page, int pageSize) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();
        addFilter(where, params, "namespace", namespace);
        addFilter(where, params, "resource_type", resourceType);
        addFilter(where, params, "resource_name", resourceName);
        addFilter(where, params, "action", operation);
        addFilter(where, params, "status", status);
        if (startTime != null) {
            where.append(" AND created_at >= ?");
            params.add(startTime);
        }
        if (endTime != null) {
            where.append(" AND created_at <= ?");
            params.add(endTime);
        }

        List<Long> counts = jdbcTemplate.query("SELECT COUNT(*) FROM operation_audits" + where,
                ps -> bind(ps, params), (rs, rowNum) -> rs.getLong(1));
        Long total = counts.isEmpty() ? 0L : counts.get(0);
        String selectSql = "SELECT * FROM operation_audits" + where
                + " ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?";
        List<Object> queryParams = new ArrayList<>(params);
        queryParams.add(pageSize);
        queryParams.add((page - 1) * pageSize);
        List<Map<String, Object>> items = jdbcTemplate.query(selectSql, ps -> bind(ps, queryParams),
                (rs, rowNum) -> toAuditInfo(mapRow(rs)));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("total", total == null ? 0L : total);
        result.put("page", page);
        result.put("page_size", pageSize);
        return result;
    }

    public Map<String, Object> getAudit(long id) {
        List<Map<String, Object>> rows = jdbcTemplate.query("SELECT * FROM operation_audits WHERE id = ?",
                ps -> ps.setLong(1, id), (rs, rowNum) -> toAuditInfo(mapRow(rs)));
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> getRequestStatus(String requestId) {
        List<Map<String, Object>> rows = jdbcTemplate.query("SELECT * FROM operation_audits WHERE request_id = ?",
                ps -> ps.setString(1, requestId), (rs, rowNum) -> toStatusInfo(mapRow(rs)));
        return rows.isEmpty() ? null : rows.get(0);
    }

    public AuditRow findByRequestId(String requestId) {
        List<AuditRow> rows = jdbcTemplate.query("SELECT * FROM operation_audits WHERE request_id = ?",
                ps -> ps.setString(1, requestId), (rs, rowNum) -> mapRow(rs));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void bind(PreparedStatement ps, List<Object> params) throws SQLException {
        for (int i = 0; i < params.size(); i++) {
            Object value = params.get(i);
            if (value instanceof String s) {
                ps.setString(i + 1, s);
            } else if (value instanceof OffsetDateTime ts) {
                ps.setObject(i + 1, ts);
            } else if (value instanceof Integer n) {
                ps.setInt(i + 1, n);
            } else {
                ps.setObject(i + 1, value);
            }
        }
    }

    private void addFilter(StringBuilder where, List<Object> params, String column, String value) {
        if (value != null && !value.isEmpty()) {
            where.append(" AND ").append(column).append(" = ?");
            params.add(value);
        }
    }

    private AuditRow mapRow(ResultSet rs) throws SQLException {
        return new AuditRow(
                rs.getLong("id"),
                rs.getString("action"),
                rs.getString("resource_type"),
                rs.getString("resource_name"),
                rs.getString("namespace"),
                rs.getString("operator"),
                rs.getString("status"),
                rs.getString("request_data"),
                rs.getString("request_id"),
                rs.getString("request_fingerprint"),
                rs.getString("result_data"),
                rs.getString("error_type"),
                rs.getString("error_message"),
                readTimestamp(rs, "created_at"),
                readTimestamp(rs, "finished_at"));
    }

    private OffsetDateTime readTimestamp(ResultSet rs, String column) throws SQLException {
        try {
            return rs.getObject(column, OffsetDateTime.class);
        } catch (SQLException ex) {
            java.sql.Timestamp ts = rs.getTimestamp(column);
            return ts == null ? null : ts.toInstant().atOffset(ZoneOffset.UTC);
        }
    }

    private Map<String, Object> toAuditInfo(AuditRow row) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", row.id());
        map.put("resource_type", row.resourceType());
        map.put("resource_name", row.resourceName());
        map.put("namespace", row.namespace());
        map.put("operator", row.operator());
        map.put("status", row.status());
        map.put("request_payload", parseJson(row.requestDataJson()));
        map.put("operation", row.action());
        map.put("error_type", row.errorType());
        map.put("error_message", row.errorMessage());
        map.put("created_at", row.createdAt());
        map.put("finished_at", row.finishedAt());
        return map;
    }

    private Map<String, Object> toStatusInfo(AuditRow row) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("request_id", row.requestId());
        map.put("action", row.action());
        map.put("resource_type", row.resourceType());
        map.put("resource_name", row.resourceName());
        map.put("namespace", row.namespace());
        map.put("status", row.status());
        map.put("result_data", parseJson(row.resultDataJson()));
        map.put("error_type", row.errorType());
        map.put("error_message", row.errorMessage());
        map.put("created_at", row.createdAt());
        map.put("finished_at", row.finishedAt());
        return map;
    }

    private JsonNode parseJson(String json) {
        if (json == null) {
            return null;
        }
        try {
            return objectMapper.readTree(json);
        } catch (JsonProcessingException ex) {
            return null;
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("JSON serialization failed", ex);
        }
    }

    public String fingerprint(String action, String resourceName, String namespace, String operator,
                              Map<String, Object> requestData) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("action", action);
        payload.put("resource_name", resourceName);
        payload.put("namespace", namespace);
        payload.put("operator", operator);
        payload.put("request_data", requestData);
        try {
            StringBuilder builder = new StringBuilder();
            writeCanonical(payload, builder);
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(builder.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Failed to compute request fingerprint", ex);
        }
    }

    // 规范 JSON 序列化：键按字典序、无多余空白、非 ASCII 字符转义，用于请求指纹。
    private void writeCanonical(Object value, StringBuilder out) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof String s) {
            appendJsonString(s, out);
        } else if (value instanceof Boolean || value instanceof Number) {
            out.append(value);
        } else if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                sorted.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            out.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> entry : sorted.entrySet()) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                appendJsonString(entry.getKey(), out);
                out.append(':');
                writeCanonical(entry.getValue(), out);
            }
            out.append('}');
        } else if (value instanceof Iterable<?> iterable) {
            out.append('[');
            boolean first = true;
            for (Object item : iterable) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                writeCanonical(item, out);
            }
            out.append(']');
        } else {
            appendJsonString(String.valueOf(value), out);
        }
    }

    private void appendJsonString(String s, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20 || c >= 0x7f) {
                        out.append("\\u");
                        String hex = Integer.toHexString(c);
                        out.append("0".repeat(4 - hex.length())).append(hex);
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    public Object sanitize(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                String lower = key.toLowerCase(Locale.ROOT);
                boolean sensitive = SENSITIVE_MARKERS.stream().anyMatch(lower::contains);
                copy.put(key, sensitive ? "[REDACTED]" : sanitize(entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>();
            for (Object item : list) {
                copy.add(sanitize(item));
            }
            return copy;
        }
        return value;
    }

    private String jsonPlaceholder() {
        return isPostgres() ? "CAST(? AS jsonb)" : "?";
    }

    private boolean isPostgres() {
        Boolean cached = postgres;
        if (cached != null) {
            return cached;
        }
        boolean detected = false;
        try {
            String product = jdbcTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<String>) conn ->
                    conn.getMetaData().getDatabaseProductName());
            detected = product != null && product.toLowerCase(Locale.ROOT).contains("postgresql");
        } catch (DataAccessException ignored) {
            // 数据库不可用时让后续 SQL 抛出具体错误。
        }
        postgres = detected;
        return detected;
    }

    public void recordAction(String action, String resourceType, String resourceName, String namespace,
                             Object requestData, String status, Object resultData,
                             String errorType, String errorMessage, String operator) {
        String safeAction = truncate(action, 32);
        String safeResourceType = truncate(resourceType == null ? "resource" : resourceType, 64);
        String safeResourceName = truncate(resourceName == null ? "-" : resourceName, 253);
        String safeNamespace = truncate(namespace == null || namespace.isBlank() ? "-" : namespace, 63);
        String safeStatus = truncate(status, 16);
        String operatorValue = truncate(operator == null || operator.isBlank() ? "local-dev" : operator, 255);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        String requestJson = toJson(sanitize(requestData == null ? Map.of() : requestData));
        String resultJson = resultData == null ? null : toJson(sanitize(resultData));
        String safeErrorMessage = errorMessage == null ? null : truncate(errorMessage, 512);
        String requestId = java.util.UUID.randomUUID().toString();
        String placeholder = jsonPlaceholder();
        jdbcTemplate.update(connection -> {
            String sql = "INSERT INTO operation_audits (action, resource_type, resource_name, namespace, operator, "
                    + "status, request_data, result_data, error_type, error_message, request_id, created_at, updated_at, finished_at) "
                    + "VALUES (?,?,?,?,?,?," + placeholder + "," + placeholder + ",?,?,?,?,?,?)";
            PreparedStatement ps = connection.prepareStatement(sql);
            ps.setString(1, safeAction);
            ps.setString(2, safeResourceType);
            ps.setString(3, safeResourceName);
            ps.setString(4, safeNamespace);
            ps.setString(5, operatorValue);
            ps.setString(6, safeStatus);
            ps.setString(7, requestJson);
            if (resultJson == null) {
                ps.setNull(8, Types.VARCHAR);
            } else {
                ps.setString(8, resultJson);
            }
            ps.setString(9, errorType == null ? null : truncate(errorType, 128));
            ps.setString(10, safeErrorMessage);
            ps.setString(11, requestId);
            ps.setObject(12, now);
            ps.setObject(13, now);
            ps.setObject(14, now);
            return ps;
        });
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    public void checkDatabase() {
        jdbcTemplate.queryForObject("SELECT 1", Integer.class);
    }

    public OffsetDateTime normalizeUtc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
