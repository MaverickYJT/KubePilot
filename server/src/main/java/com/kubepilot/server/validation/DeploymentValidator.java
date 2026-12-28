package com.kubepilot.server.validation;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.kubepilot.server.error.RequestValidationException;

public final class DeploymentValidator {
    private static final Pattern DNS_NAME = Pattern.compile("^[a-z0-9](?:[-a-z0-9.]*[a-z0-9])?$");
    private static final Pattern DNS_LABEL = Pattern.compile("^[a-z0-9](?:[-a-z0-9]*[a-z0-9])?$");
    private static final Pattern LABEL_KEY = Pattern.compile(
            "^(?:[a-z0-9](?:[-a-z0-9]*[a-z0-9])?\\.)*[a-z0-9](?:[-a-z0-9]*[a-z0-9])?/[A-Za-z0-9](?:[-_.A-Za-z0-9]*[A-Za-z0-9])?$|^[A-Za-z0-9](?:[-_.A-Za-z0-9]*[A-Za-z0-9])?$");
    private static final Pattern LABEL_VALUE = Pattern.compile("^(?:[A-Za-z0-9](?:[-_.A-Za-z0-9]*[A-Za-z0-9])?)?$");
    private static final Pattern INT_VALUE = Pattern.compile("-?(?:0|[1-9][0-9]*)");
    private static final Pattern EFFECT = Pattern.compile("^(|NoSchedule|PreferNoSchedule|NoExecute)$");
    private static final Set<String> OPERATORS = Set.of("In", "NotIn", "Exists", "DoesNotExist", "Gt", "Lt");

    private DeploymentValidator() {
    }

    public static Map<String, Object> validateCreate(JsonNode body) {
        requireObject(body);
        checkAllowed(body, Set.of("name", "namespace", "replicas", "container_name", "image", "container_port",
                "labels", "requests", "limits", "scheduling"));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", requiredString(body, "name", 1, 253, DNS_NAME));
        result.put("namespace", requiredString(body, "namespace", 1, 63, DNS_LABEL));
        result.put("replicas", optionalInt(body, "replicas", 1, 0, 100));
        result.put("container_name", requiredString(body, "container_name", 1, 63, DNS_LABEL));
        result.put("image", requiredImage(body, "image", true));
        result.put("container_port", optionalNullableInt(body, "container_port", 1, 65535));
        result.put("labels", optionalStringMap(body, "labels", false));

        Map<String, String> requests = optionalStringMapTyped(body, "requests");
        Map<String, String> limits = optionalStringMapTyped(body, "limits");
        validateResources(requests, limits);
        result.put("requests", new LinkedHashMap<>(requests));
        result.put("limits", new LinkedHashMap<>(limits));

        JsonNode schedulingNode = body.has("scheduling") ? body.get("scheduling") : objectMapperMissing();
        result.put("scheduling", validateScheduling(schedulingNode));
        return result;
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();

    private static JsonNode objectMapperMissing() {
        return MAPPER.createObjectNode();
    }

    public static Map<String, Object> validateUpdate(JsonNode body) {
        requireObject(body);
        checkAllowed(body, Set.of("resource_version", "replicas", "image", "requests", "limits", "scheduling"));
        if (!body.has("resource_version")) {
            throw invalid();
        }
        String rv = requiredString(body, "resource_version", 1, 128, null);
        if (rv == null) {
            throw invalid();
        }

        // 先按完整模型归一化并校验，再按显式出现的 key 过滤（等价 model_dump(exclude_unset=True)）。
        Map<String, Object> normalized = new LinkedHashMap<>();
        normalized.put("resource_version", rv);
        if (body.has("replicas") && !body.get("replicas").isNull()) {
            normalized.put("replicas", requiredIntValue(body.get("replicas"), 0, 100));
        } else {
            normalized.put("replicas", null);
        }
        normalized.put("image", body.has("image") && body.get("image").isNull() ? null
                : (body.has("image") ? requiredString(body, "image", 1, 1024, null) : null));

        Map<String, String> requests = body.has("requests") ? nullableStringMapTyped(body.get("requests")) : Map.of();
        Map<String, String> limits = body.has("limits") ? nullableStringMapTyped(body.get("limits")) : Map.of();
        if (body.has("requests") || body.has("limits")) {
            if (requests == null || limits == null) {
                throw invalid();
            }
            validateResources(requests, limits);
        }
        normalized.put("requests", requests == null ? null : new LinkedHashMap<>(requests));
        normalized.put("limits", limits == null ? null : new LinkedHashMap<>(limits));

        if (body.has("scheduling")) {
            JsonNode sched = body.get("scheduling");
            normalized.put("scheduling", sched.isNull() ? null : validateScheduling(sched));
        } else {
            normalized.put("scheduling", null);
        }

        Map<String, Object> explicit = new LinkedHashMap<>();
        for (String key : List.of("resource_version", "replicas", "image", "requests", "limits", "scheduling")) {
            if (!body.has(key)) {
                continue;
            }
            if (key.equals("replicas") && body.get(key).isNull()) {
                throw invalid();
            }
            if (key.equals("image") && body.get(key).isNull()) {
                throw invalid();
            }
            if ((key.equals("requests") || key.equals("limits")) && body.get(key).isNull()) {
                throw invalid();
            }
            Object normVal = normalized.get(key);
            if (key.equals("scheduling") && normVal != null) {
                explicit.put(key, filterExplicit(normVal, body.get(key)));
            } else {
                explicit.put(key, normVal);
            }
        }
        return explicit;
    }

    private static Object filterExplicit(Object normalized, JsonNode original) {
        if (original == null || original.isNull()) {
            return null;
        }
        if (normalized instanceof Map<?, ?> normMap && original.isObject()) {
            Map<String, Object> filtered = new LinkedHashMap<>();
            Iterator<Map.Entry<String, JsonNode>> it = original.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> entry = it.next();
                if (normMap.containsKey(entry.getKey())) {
                    filtered.put(entry.getKey(), filterExplicit(normMap.get(entry.getKey()), entry.getValue()));
                }
            }
            return filtered;
        }
        if (normalized instanceof List<?> normList && original.isArray()) {
            List<Object> filtered = new ArrayList<>();
            for (int i = 0; i < original.size() && i < normList.size(); i++) {
                filtered.add(filterExplicit(normList.get(i), original.get(i)));
            }
            return filtered;
        }
        return normalized;
    }

    private static Map<String, Object> validateScheduling(JsonNode node) {
        requireObject(node);
        checkAllowed(node, Set.of("node_selector", "node_affinity", "tolerations"));
        Map<String, Object> result = new LinkedHashMap<>();

        Map<String, String> selector = node.has("node_selector")
                ? requireStringMap(node.get("node_selector")) : Map.of();
        for (Map.Entry<String, String> entry : selector.entrySet()) {
            if (!validLabelKey(entry.getKey()) || !validLabelValue(entry.getValue())) {
                throw invalid();
            }
        }
        result.put("node_selector", new LinkedHashMap<>(selector));

        JsonNode affinity = node.has("node_affinity") ? node.get("node_affinity") : null;
        result.put("node_affinity", affinity == null || affinity.isNull() ? null : validateNodeAffinity(affinity));

        List<Object> tolerations = new ArrayList<>();
        if (node.has("tolerations")) {
            JsonNode arr = node.get("tolerations");
            if (!arr.isArray()) {
                throw invalid();
            }
            for (JsonNode item : arr) {
                tolerations.add(validateToleration(item));
            }
        }
        result.put("tolerations", tolerations);
        return result;
    }

    private static Map<String, Object> validateNodeAffinity(JsonNode node) {
        requireObject(node);
        checkAllowed(node, Set.of("required", "preferred"));
        Map<String, Object> result = new LinkedHashMap<>();

        if (!node.has("required") || node.get("required").isNull()) {
            result.put("required", null);
        } else {
            result.put("required", validateTermList(node.get("required")));
        }

        List<Object> preferred = new ArrayList<>();
        if (node.has("preferred")) {
            JsonNode arr = node.get("preferred");
            if (!arr.isArray()) {
                throw invalid();
            }
            for (JsonNode item : arr) {
                requireObject(item);
                checkAllowed(item, Set.of("weight", "preference"));
                if (!item.has("weight") || !item.has("preference")) {
                    throw invalid();
                }
                int weight = requiredIntValue(item.get("weight"), 1, 100);
                if (!item.get("preference").isObject()) {
                    throw invalid();
                }
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("weight", weight);
                p.put("preference", validateTerm(item.get("preference")));
                preferred.add(p);
            }
        }
        result.put("preferred", preferred);
        return result;
    }

    private static List<Object> validateTermList(JsonNode arr) {
        if (!arr.isArray()) {
            throw invalid();
        }
        List<Object> list = new ArrayList<>();
        for (JsonNode item : arr) {
            list.add(validateTerm(item));
        }
        return list;
    }

    private static Map<String, Object> validateTerm(JsonNode node) {
        requireObject(node);
        checkAllowed(node, Set.of("match_expressions", "match_fields"));
        List<Object> expressions = node.has("match_expressions") ? validateRequirementList(node.get("match_expressions")) : List.of();
        List<Object> fields = node.has("match_fields") ? validateRequirementList(node.get("match_fields")) : List.of();
        if (expressions.isEmpty() && fields.isEmpty()) {
            throw invalid();
        }
        for (Object item : fields) {
            Map<?, ?> req = (Map<?, ?>) item;
            if (!"metadata.name".equals(req.get("key"))) {
                throw invalid();
            }
            Object op = req.get("operator");
            if ("Gt".equals(op) || "Lt".equals(op)) {
                throw invalid();
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("match_expressions", expressions);
        result.put("match_fields", fields);
        return result;
    }

    private static List<Object> validateRequirementList(JsonNode arr) {
        if (!arr.isArray()) {
            throw invalid();
        }
        List<Object> list = new ArrayList<>();
        for (JsonNode item : arr) {
            requireObject(item);
            checkAllowed(item, Set.of("key", "operator", "values"));
            String key = requiredString(item, "key", 1, 317, null);
            String operator = requiredString(item, "operator", null, null, null);
            List<String> values = new ArrayList<>();
            if (item.has("values")) {
                JsonNode vals = item.get("values");
                if (!vals.isArray()) {
                    throw invalid();
                }
                for (JsonNode v : vals) {
                    if (!v.isTextual()) {
                        throw invalid();
                    }
                    values.add(v.asText());
                }
            }
            if (!validLabelKey(key) || !OPERATORS.contains(operator)) {
                throw invalid();
            }
            if (("In".equals(operator) || "NotIn".equals(operator)) && values.isEmpty()) {
                throw invalid();
            }
            if (("Exists".equals(operator) || "DoesNotExist".equals(operator)) && !values.isEmpty()) {
                throw invalid();
            }
            if ("Gt".equals(operator) || "Lt".equals(operator)) {
                if (values.size() != 1 || !INT_VALUE.matcher(values.get(0)).matches()) {
                    throw invalid();
                }
            }
            for (String value : values) {
                if (!validLabelValue(value)) {
                    throw invalid();
                }
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("key", key);
            result.put("operator", operator);
            result.put("values", values);
            list.add(result);
        }
        return list;
    }

    private static Map<String, Object> validateToleration(JsonNode node) {
        requireObject(node);
        checkAllowed(node, Set.of("key", "operator", "value", "effect", "toleration_seconds"));
        String key = optionalString(node, "key", "");
        String operator = optionalString(node, "operator", "Equal");
        String value = optionalString(node, "value", "");
        String effect = optionalString(node, "effect", "");
        Long seconds = optionalNullableLong(node, "toleration_seconds");

        if (key.length() > 317 || !EFFECT.matcher(effect).matches()) {
            throw invalid();
        }
        if (!operator.equals("Equal") && !operator.equals("Exists")) {
            throw invalid();
        }
        if (!key.isEmpty() && !validLabelKey(key)) {
            throw invalid();
        }
        if (!validLabelValue(value)) {
            throw invalid();
        }
        if (operator.equals("Exists") && !value.isEmpty()) {
            throw invalid();
        }
        if (key.isEmpty() && !operator.equals("Exists")) {
            throw invalid();
        }
        if (seconds != null && (seconds < 0 || !effect.equals("NoExecute"))) {
            throw invalid();
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("key", key);
        result.put("operator", operator);
        result.put("value", value);
        result.put("effect", effect);
        result.put("toleration_seconds", seconds);
        return result;
    }

    private static void validateResources(Map<String, String> requests, Map<String, String> limits) {
        for (Map.Entry<String, String> entry : requests.entrySet()) {
            if ((!entry.getKey().equals("cpu") && !entry.getKey().equals("memory"))) {
                throw invalid();
            }
            parseQuantity(entry.getValue(), entry.getKey());
        }
        for (Map.Entry<String, String> entry : limits.entrySet()) {
            if ((!entry.getKey().equals("cpu") && !entry.getKey().equals("memory"))) {
                throw invalid();
            }
            parseQuantity(entry.getValue(), entry.getKey());
        }
        for (Map.Entry<String, String> entry : requests.entrySet()) {
            String limit = limits.get(entry.getKey());
            if (limit != null) {
                BigDecimal req = parseQuantity(entry.getValue(), entry.getKey());
                BigDecimal lim = parseQuantity(limit, entry.getKey());
                if (req.compareTo(lim) > 0) {
                    throw invalid();
                }
            }
        }
    }

    private static BigDecimal parseQuantity(String value, String resource) {
        try {
            return QuantityParser.parse(value, resource);
        } catch (IllegalArgumentException ex) {
            throw invalid();
        }
    }

    private static boolean validLabelKey(String value) {
        if (value == null || !LABEL_KEY.matcher(value).matches()) {
            return false;
        }
        int slash = value.indexOf('/');
        if (slash < 0) {
            return value.length() <= 63;
        }
        String prefix = value.substring(0, slash);
        String name = value.substring(slash + 1);
        if (prefix.length() > 253 || name.length() > 63) {
            return false;
        }
        for (String part : prefix.split("\\.", -1)) {
            if (part.length() > 63) {
                return false;
            }
        }
        return true;
    }

    private static boolean validLabelValue(String value) {
        return value != null && value.length() <= 63 && LABEL_VALUE.matcher(value).matches();
    }

    private static void requireObject(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw invalid();
        }
    }

    private static void checkAllowed(JsonNode node, Set<String> allowed) {
        Iterator<String> names = node.fieldNames();
        while (names.hasNext()) {
            if (!allowed.contains(names.next())) {
                throw invalid();
            }
        }
    }

    private static String requiredString(JsonNode node, String field, Integer min, Integer max, Pattern pattern) {
        if (!node.has(field) || !node.get(field).isTextual()) {
            throw invalid();
        }
        String value = node.get(field).asText();
        checkStringConstraints(value, min, max, pattern);
        return value;
    }

    private static String requiredImage(JsonNode node, String field, boolean nonWhitespace) {
        String value = requiredString(node, field, 1, 1024, null);
        if (nonWhitespace) {
            for (int i = 0; i < value.length(); i++) {
                if (Character.isWhitespace(value.charAt(i))) {
                    throw invalid();
                }
            }
        }
        return value;
    }

    private static String optionalString(JsonNode node, String field, String fallback) {
        if (!node.has(field)) {
            return fallback;
        }
        JsonNode value = node.get(field);
        if (!value.isTextual()) {
            throw invalid();
        }
        return value.asText();
    }

    private static void checkStringConstraints(String value, Integer min, Integer max, Pattern pattern) {
        if (min != null && value.length() < min) {
            throw invalid();
        }
        if (max != null && value.length() > max) {
            throw invalid();
        }
        if (pattern != null && !pattern.matcher(value).matches()) {
            throw invalid();
        }
    }

    private static int requiredIntValue(JsonNode node, int min, int max) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToInt()) {
            throw invalid();
        }
        int value = node.asInt();
        if (value < min || value > max) {
            throw invalid();
        }
        return value;
    }

    private static Integer optionalInt(JsonNode node, String field, int fallback, int min, int max) {
        if (!node.has(field)) {
            return fallback;
        }
        return requiredIntValue(node.get(field), min, max);
    }

    private static Integer optionalNullableInt(JsonNode node, String field, int min, int max) {
        if (!node.has(field) || node.get(field).isNull()) {
            return null;
        }
        return requiredIntValue(node.get(field), min, max);
    }

    private static Long optionalNullableLong(JsonNode node, String field) {
        if (!node.has(field) || node.get(field).isNull()) {
            return null;
        }
        JsonNode value = node.get(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw invalid();
        }
        return value.asLong();
    }

    private static Map<String, String> optionalStringMap(JsonNode node, String field, boolean validateLabels) {
        Map<String, String> map = optionalStringMapTyped(node, field);
        return new LinkedHashMap<>(map);
    }

    private static Map<String, String> optionalStringMapTyped(JsonNode node, String field) {
        if (!node.has(field)) {
            return new LinkedHashMap<>();
        }
        return requireStringMap(node.get(field));
    }

    private static Map<String, String> nullableStringMapTyped(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        return requireStringMap(node);
    }

    private static Map<String, String> requireStringMap(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw invalid();
        }
        Map<String, String> map = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> it = node.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> entry = it.next();
            if (!entry.getValue().isTextual()) {
                throw invalid();
            }
            map.put(entry.getKey(), entry.getValue().asText());
        }
        return map;
    }

    private static RequestValidationException invalid() {
        return new RequestValidationException();
    }
}
