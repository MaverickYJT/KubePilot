package com.kubepilot.server.f2.discovery;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.kubepilot.server.observability.FeatureJson;
import org.springframework.stereotype.Component;

@Component
public class ProbeParser {

    public Map<String, String> parseOutput(String parserType, String stdout, String stderr, Object mapping) {
        String type = parserType == null || parserType.isBlank() ? "regex" : parserType.trim().toLowerCase();
        Map<String, Object> mappingMap = FeatureJson.asMap(mapping);
        Map<String, String> fields = new LinkedHashMap<>();
        String safeStdout = stdout == null ? "" : stdout;
        String safeStderr = stderr == null ? "" : stderr;

        JsonNode jsonRoot = null;
        boolean jsonLoaded = false;
        Map<String, String> kvPairs = null;

        if ("plain".equals(type)) {
            String value = plainValue(safeStdout);
            if (value.isEmpty()) {
                value = plainValue(safeStderr);
            }
            if (!value.isEmpty()) {
                if (mappingMap.isEmpty()) {
                    fields.put("version", value);
                } else {
                    for (String field : mappingMap.keySet()) {
                        fields.put(field, value);
                    }
                }
            }
            return fields;
        }

        for (Map.Entry<String, Object> entry : mappingMap.entrySet()) {
            String field = entry.getKey();
            Object spec = entry.getValue();
            String effectiveType = type;
            if (spec instanceof Map<?, ?> specMap) {
                Object override = specMap.get("parser_type");
                if (override != null && !String.valueOf(override).isBlank()) {
                    effectiveType = String.valueOf(override).trim().toLowerCase();
                }
            }
            String value = switch (effectiveType) {
                case "regex" -> extractRegex(safeStdout, safeStderr, spec);
                case "json" -> {
                    if (!jsonLoaded) {
                        jsonRoot = readJson(safeStdout);
                        if (jsonRoot == null) {
                            jsonRoot = readJson(safeStderr);
                        }
                        jsonLoaded = true;
                    }
                    String path = jsonPathOf(spec);
                    yield jsonRoot == null || path.isEmpty() ? null : readJsonPath(jsonRoot, path);
                }
                case "kv" -> {
                    if (kvPairs == null) {
                        kvPairs = parseKeyValues(safeStdout.isBlank() ? safeStderr : safeStdout);
                    }
                    String key = keyOf(spec);
                    yield key.isEmpty() ? null : kvPairs.get(key);
                }
                case "plain" -> plainValue(safeStdout);
                default -> null;
            };
            if (value != null && !value.isBlank()) {
                fields.put(field, DiscoveryRedactor.redact(value.trim()));
            }
        }
        return fields;
    }

    private String extractRegex(String stdout, String stderr, Object spec) {
        String regex;
        Object groupObj = 1;
        if (spec instanceof String s) {
            regex = s;
        } else if (spec instanceof Map<?, ?> map) {
            Object r = map.get("regex");
            if (r == null) {
                r = map.get("pattern");
            }
            if (r == null) {
                return null;
            }
            regex = String.valueOf(r);
            if (map.get("group") != null) {
                groupObj = map.get("group");
            }
        } else {
            return null;
        }
        try {
            Pattern pattern = Pattern.compile(regex, Pattern.DOTALL);
            for (String source : List.of(stdout, stderr)) {
                if (source == null || source.isEmpty()) {
                    continue;
                }
                Matcher matcher = pattern.matcher(source);
                while (matcher.find()) {
                    String value = groupValue(matcher, groupObj);
                    if (value != null && !value.isBlank()) {
                        return value.trim();
                    }
                    if (groupObj instanceof Number n && n.intValue() == 0 && !matcher.group().isBlank()) {
                        return matcher.group().trim();
                    }
                }
            }
        } catch (Exception ignored) {
            // Invalid regex or missing group at runtime: skip field gracefully.
        }
        return null;
    }

    private String groupValue(Matcher matcher, Object groupObj) {
        try {
            if (groupObj instanceof String name && !name.isBlank()) {
                if (name.matches("\\d+")) {
                    return matcher.group(Integer.parseInt(name));
                }
                return matcher.group(name);
            }
            int group = FeatureJson.integer(groupObj, 1);
            if (group == 0) {
                for (int g = 1; g <= matcher.groupCount(); g++) {
                    String candidate = matcher.group(g);
                    if (candidate != null && !candidate.isBlank()) {
                        return candidate;
                    }
                }
                return matcher.group(0);
            }
            return matcher.group(group);
        } catch (Exception ex) {
            return null;
        }
    }

    public String readJsonPath(JsonNode root, String path) {
        String normalized = path == null ? "" : path.trim();
        if (normalized.startsWith("$.")) {
            normalized = normalized.substring(2);
        } else if (normalized.equals("$")) {
            return root != null && root.isValueNode() ? root.asText() : null;
        }
        if (normalized.isEmpty() || root == null) {
            return null;
        }
        JsonNode current = root;
        for (String segment : normalized.split("\\.")) {
            if (current == null || current.isNull()) {
                return null;
            }
            if (segment.isEmpty()) {
                continue;
            }
            if (current.isArray() && segment.matches("\\d+")) {
                int idx = Integer.parseInt(segment);
                current = idx < current.size() ? current.get(idx) : null;
            } else {
                current = current.get(segment);
            }
        }
        if (current == null || current.isNull() || !current.isValueNode()) {
            return null;
        }
        return current.asText();
    }

    public Map<String, String> parseKeyValues(String text) {
        Map<String, String> result = new LinkedHashMap<>();
        if (text == null) {
            return result;
        }
        for (String rawLine : text.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int eq = line.indexOf('=');
            int colon = line.indexOf(':');
            int sep;
            if (eq >= 0 && colon >= 0) {
                sep = Math.min(eq, colon);
            } else {
                sep = Math.max(eq, colon);
            }
            if (sep <= 0) {
                continue;
            }
            String key = line.substring(0, sep).trim();
            String value = line.substring(sep + 1).trim();
            if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\""))
                    || (value.startsWith("'") && value.endsWith("'")))) {
                value = value.substring(1, value.length() - 1).trim();
            }
            if (!key.isEmpty()) {
                result.put(key, value);
            }
        }
        return result;
    }

    private JsonNode readJson(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return FeatureJson.MAPPER.readTree(text.trim());
        } catch (Exception ex) {
            return null;
        }
    }

    private String jsonPathOf(Object spec) {
        if (spec instanceof String s) {
            return s;
        }
        if (spec instanceof Map<?, ?> map) {
            Object p = map.get("json_path");
            return p == null ? "" : String.valueOf(p);
        }
        return "";
    }

    private String keyOf(Object spec) {
        if (spec instanceof String s) {
            return s;
        }
        if (spec instanceof Map<?, ?> map) {
            Object k = map.get("key");
            return k == null ? "" : String.valueOf(k);
        }
        return "";
    }

    public String plainValue(String stdout) {
        if (stdout == null) {
            return "";
        }
        String trimmed = stdout.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        for (String line : trimmed.split("\\R")) {
            if (!line.isBlank()) {
                String value = line.trim();
                return value.length() <= 128 ? value : value.substring(0, 128);
            }
        }
        return trimmed.substring(0, Math.min(128, trimmed.length()));
    }

    /**
     * Evaluates metadata_mapping: field -> extractor or list of extractors.
     * Extractor: {source: "image|command|args|label.KEY|annotation.KEY|env.NAME|port", regex?: "...", group?: 1, value?: "literal"}.
     * Returns field -> [value, evidenceSnippet].
     */
    public Map<String, String[]> applyMetadataMapping(Map<String, Object> metadataMapping, Map<String, Object> pod,
                                                      Map<String, Object> preferredContainer) {
        Map<String, String[]> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : metadataMapping.entrySet()) {
            String field = entry.getKey();
            List<Object> specs = entry.getValue() instanceof List<?> ? FeatureJson.asList(entry.getValue())
                    : List.of(entry.getValue());
            for (Object specObj : specs) {
                String[] extracted = extractFromMetadata(field, specObj, pod, preferredContainer);
                if (extracted != null && extracted[0] != null && !extracted[0].isBlank()) {
                    result.put(field, extracted);
                    if (!"ports".equals(field) && !"port".equals(field)) {
                        break;
                    }
                }
            }
        }
        return result;
    }

    private String[] extractFromMetadata(String field, Object specObj, Map<String, Object> pod,
                                         Map<String, Object> preferredContainer) {
        Map<String, Object> spec;
        if (specObj instanceof Map<?, ?>) {
            spec = FeatureJson.asMap(specObj);
        } else if (specObj instanceof String s) {
            spec = Map.of("source", "image", "regex", s);
        } else {
            return null;
        }
        String source = FeatureJson.string(spec.get("source"), "image");
        String raw = metadataSourceValue(source, pod, preferredContainer);
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        String value = null;
        String regexStr = spec.get("regex") != null ? String.valueOf(spec.get("regex")) : null;
        if (regexStr != null && !regexStr.isEmpty()) {
            try {
                Matcher m = Pattern.compile(regexStr).matcher(raw);
                if (m.find()) {
                    Object groupObj = spec.getOrDefault("group", 1);
                    value = groupValue(m, groupObj);
                    if (spec.get("value") != null) {
                        value = String.valueOf(spec.get("value"));
                    }
                    String snippet = DiscoveryRedactor.snippet(m.group(), 256);
                    if (value != null) {
                        return new String[]{DiscoveryRedactor.redact(value.trim()), snippet};
                    }
                }
                return null;
            } catch (Exception ex) {
                return null;
            }
        }
        if (spec.get("value") != null) {
            return new String[]{String.valueOf(spec.get("value")), DiscoveryRedactor.snippet(raw, 256)};
        }
        if ("port".equals(field) || "management_port".equals(field) || "ports".equals(field)) {
            Matcher digits = Pattern.compile("\\d{1,5}").matcher(raw);
            List<String> found = new ArrayList<>();
            while (digits.find()) {
                int p = Integer.parseInt(digits.group());
                if (p > 0 && p <= 65535) {
                    found.add(String.valueOf(p));
                }
            }
            if (!found.isEmpty()) {
                return new String[]{String.join(",", found), found.get(0)};
            }
            return null;
        }
        value = raw.trim();
        if (value.length() > 128) {
            value = value.substring(0, 128);
        }
        return value.isEmpty() ? null : new String[]{DiscoveryRedactor.redact(value), DiscoveryRedactor.snippet(raw, 256)};
    }

    private String metadataSourceValue(String source, Map<String, Object> pod, Map<String, Object> container) {
        Map<String, Object> target = container != null && !container.isEmpty() ? container : firstContainer(pod);
        String lower = source.toLowerCase();
        if (lower.equals("image")) {
            String img = target != null ? FeatureJson.string(target.get("image"), "") : "";
            return img.isEmpty() ? allImages(pod) : img;
        }
        if (lower.equals("command")) {
            return target == null ? "" : joinWords(target.get("command")) + " " + joinWords(target.get("args"));
        }
        if (lower.equals("args")) {
            return target == null ? "" : joinWords(target.get("args"));
        }
        if (lower.startsWith("label.")) {
            Map<String, Object> labels = FeatureJson.asMap(pod.get("labels"));
            return FeatureJson.string(labels.get(source.substring(6)), "");
        }
        if (lower.startsWith("labels.")) {
            Map<String, Object> labels = FeatureJson.asMap(pod.get("labels"));
            return FeatureJson.string(labels.get(source.substring(7)), "");
        }
        if (lower.startsWith("annotation.")) {
            Map<String, Object> annotations = FeatureJson.asMap(pod.get("annotations"));
            return FeatureJson.string(annotations.get(source.substring(11)), "");
        }
        if (lower.startsWith("annotations.")) {
            Map<String, Object> annotations = FeatureJson.asMap(pod.get("annotations"));
            return FeatureJson.string(annotations.get(source.substring(12)), "");
        }
        if (lower.startsWith("env.")) {
            return envValue(pod, target, source.substring(4));
        }
        if (lower.startsWith("env:")) {
            return envValue(pod, target, source.substring(4));
        }
        if (lower.equals("port") || lower.equals("ports")) {
            List<String> ports = new ArrayList<>();
            for (Object c : FeatureJson.asList(pod.get("containers"))) {
                Map<String, Object> cm = FeatureJson.asMap(c);
                for (Object p : FeatureJson.asList(cm.get("ports"))) {
                    Map<String, Object> pm = FeatureJson.asMap(p);
                    int port = FeatureJson.integer(pm.get("container_port"), FeatureJson.integer(pm.get("port"), 0));
                    if (port > 0) {
                        ports.add(String.valueOf(port));
                    }
                }
            }
            return String.join(" ", ports);
        }
        return "";
    }

    private String envValue(Map<String, Object> pod, Map<String, Object> target, String name) {
        if (DiscoveryRedactor.isSensitiveName(name)) {
            return "";
        }
        if (target != null) {
            for (Object e : FeatureJson.asList(target.get("env"))) {
                Map<String, Object> em = FeatureJson.asMap(e);
                if (name.equals(FeatureJson.string(em.get("name"), "")) && em.get("value") != null) {
                    return String.valueOf(em.get("value"));
                }
            }
        }
        for (Object c : FeatureJson.asList(pod.get("containers"))) {
            Map<String, Object> cm = FeatureJson.asMap(c);
            for (Object e : FeatureJson.asList(cm.get("env"))) {
                Map<String, Object> em = FeatureJson.asMap(e);
                if (name.equals(FeatureJson.string(em.get("name"), "")) && em.get("value") != null) {
                    return String.valueOf(em.get("value"));
                }
            }
        }
        Map<String, Object> podEnv = FeatureJson.asMap(pod.get("env"));
        return podEnv.get(name) == null ? "" : String.valueOf(podEnv.get(name));
    }

    static String joinWords(Object value) {
        if (value instanceof String s) {
            return s;
        }
        List<String> parts = new ArrayList<>();
        for (Object item : FeatureJson.asList(value)) {
            if (item != null) {
                parts.add(String.valueOf(item));
            }
        }
        return String.join(" ", parts);
    }

    static Map<String, Object> firstContainer(Map<String, Object> pod) {
        for (Object c : FeatureJson.asList(pod.get("containers"))) {
            Map<String, Object> cm = FeatureJson.asMap(c);
            if (!"POD".equals(FeatureJson.string(cm.get("name"), ""))) {
                return cm;
            }
        }
        List<Object> all = FeatureJson.asList(pod.get("containers"));
        return all.isEmpty() ? null : FeatureJson.asMap(all.get(0));
    }

    private String allImages(Map<String, Object> pod) {
        List<String> images = new ArrayList<>();
        for (Object c : FeatureJson.asList(pod.get("containers"))) {
            String img = FeatureJson.string(FeatureJson.asMap(c).get("image"), "");
            if (!img.isEmpty()) {
                images.add(img);
            }
        }
        return String.join(" ", images);
    }
}
