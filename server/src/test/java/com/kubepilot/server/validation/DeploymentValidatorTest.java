package com.kubepilot.server.validation;

import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kubepilot.server.error.RequestValidationException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DeploymentValidatorTest {
    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode json(String text) {
        try {
            return mapper.readTree(text);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private Map<String, Object> createOk(String extra) {
        String base = "{\"name\":\"api\",\"namespace\":\"kubepilot\",\"container_name\":\"api\",\"image\":\"registry.example.com/api:1.0\"}";
        if (extra != null) {
            base = base.substring(0, base.length() - 1) + "," + extra + "}";
        }
        return DeploymentValidator.validateCreate(json(base));
    }

    @Test
    void createAppliesPydanticDefaults() {
        Map<String, Object> map = createOk(null);
        assertEquals(1, map.get("replicas"));
        assertNull(map.get("container_port"));
        assertEquals(Map.of(), map.get("labels"));
        assertEquals(Map.of(), map.get("requests"));
        assertEquals(Map.of(), map.get("limits"));
        Map<String, Object> expectedScheduling = new java.util.LinkedHashMap<>();
        expectedScheduling.put("node_selector", Map.of());
        expectedScheduling.put("node_affinity", null);
        expectedScheduling.put("tolerations", java.util.List.of());
        assertEquals(expectedScheduling, map.get("scheduling"));
    }

    @Test
    void rejectsUnknownFieldsAndInvalidIdentity() {
        assertThrows(RequestValidationException.class,
                () -> DeploymentValidator.validateCreate(json("{\"name\":\"api\",\"extra\":1}")));
        assertThrows(RequestValidationException.class, () -> createOk("\"replicas\":101"));
        assertThrows(RequestValidationException.class, () -> createOk("\"replicas\":-1"));
        assertThrows(RequestValidationException.class, () -> createOk("\"container_port\":0"));
        assertThrows(RequestValidationException.class, () -> createOk("\"container_port\":65536"));
        assertThrows(RequestValidationException.class, () -> createOk("\"image\":\"bad image\""));
        assertThrows(RequestValidationException.class,
                () -> DeploymentValidator.validateCreate(json(
                        "{\"name\":\"Bad_Name\",\"namespace\":\"kubepilot\",\"container_name\":\"api\",\"image\":\"img\"}")));
        assertThrows(RequestValidationException.class,
                () -> DeploymentValidator.validateCreate(json(
                        "{\"name\":\"api\",\"namespace\":\"Bad_NS\",\"container_name\":\"api\",\"image\":\"img\"}")));
    }

    @Test
    void validatesResourcesQuantitiesAndLimits() {
        assertDoesNotThrow(() -> createOk("\"requests\":{\"cpu\":\"500m\",\"memory\":\"128Mi\"},\"limits\":{\"cpu\":\"1\",\"memory\":\"256Mi\"}"));
        assertThrows(RequestValidationException.class, () -> createOk("\"requests\":{\"cpu\":\"1Gi\"}"));
        assertThrows(RequestValidationException.class, () -> createOk("\"requests\":{\"gpu\":\"1\"}"));
        assertThrows(RequestValidationException.class, () -> createOk("\"requests\":{\"memory\":\"-1Mi\"}"));
        assertThrows(RequestValidationException.class, () -> createOk("\"requests\":{\"cpu\":\"2\"},\"limits\":{\"cpu\":\"1\"}"));
        assertThrows(RequestValidationException.class, () -> createOk("\"requests\":{\"memory\":\"1.5Gi\"},\"limits\":{\"memory\":\"1000Mi\"}"));
        assertDoesNotThrow(() -> createOk("\"requests\":{\"memory\":\"1000Mi\"},\"limits\":{\"memory\":\"1Gi\"}"));
    }

    @Test
    void validatesSchedulingAndTolerations() {
        assertDoesNotThrow(() -> createOk("""
                "scheduling":{"node_selector":{"disk":"ssd"},"node_affinity":{"required":[{"match_expressions":[{"key":"zone","operator":"In","values":["a"]}]}]},"tolerations":[{"key":"dedicated","operator":"Equal","value":"gpu","effect":"NoSchedule"}]}
                """));
        // Exists 必须有空 value；Gt/Lt 只接受整数；key 为空时 operator 必须为 Exists
        assertDoesNotThrow(() -> createOk("\"scheduling\":{\"tolerations\":[{\"key\":\"\",\"operator\":\"Exists\"}]}"));
        assertThrows(RequestValidationException.class, () -> createOk("\"scheduling\":{\"tolerations\":[{\"key\":\"\",\"operator\":\"Equal\"}]}"));
        assertThrows(RequestValidationException.class, () -> createOk("\"scheduling\":{\"tolerations\":[{\"key\":\"a\",\"operator\":\"Exists\",\"value\":\"x\"}]}"));
        assertThrows(RequestValidationException.class, () -> createOk("\"scheduling\":{\"tolerations\":[{\"key\":\"a\",\"toleration_seconds\":10}]}"));
        assertDoesNotThrow(() -> createOk("\"scheduling\":{\"tolerations\":[{\"key\":\"a\",\"toleration_seconds\":10,\"effect\":\"NoExecute\"}]}"));
        assertThrows(RequestValidationException.class, () -> createOk(
                "\"scheduling\":{\"node_affinity\":{\"required\":[{\"match_expressions\":[{\"key\":\"a\",\"operator\":\"In\",\"values\":[]}]}]}}"));
        assertThrows(RequestValidationException.class, () -> createOk(
                "\"scheduling\":{\"node_affinity\":{\"required\":[{\"match_expressions\":[{\"key\":\"a\",\"operator\":\"Gt\",\"values\":[\"1.5\"]}]}]}}"));
        assertThrows(RequestValidationException.class, () -> createOk(
                "\"scheduling\":{\"node_affinity\":{\"required\":[{\"match_fields\":[{\"key\":\"metadata.name\",\"operator\":\"Gt\",\"values\":[\"1\"]}]}]}}"));
        assertThrows(RequestValidationException.class, () -> createOk(
                "\"scheduling\":{\"node_affinity\":{\"required\":[{\"match_fields\":[{\"key\":\"metadata.namespace\",\"operator\":\"In\",\"values\":[\"x\"]}]}]}}"));
        assertThrows(RequestValidationException.class, () -> createOk(
                "\"scheduling\":{\"node_affinity\":{\"required\":[{\"match_expressions\":[]}]}}"));
        assertThrows(RequestValidationException.class, () -> createOk(
                "\"scheduling\":{\"node_affinity\":{\"preferred\":[{\"weight\":0,\"preference\":{\"match_expressions\":[{\"key\":\"a\",\"operator\":\"Exists\"}]}}]}}"));
    }

    @Test
    void updatePreservesExplicitSetSemantics() {
        Map<String, Object> map = DeploymentValidator.validateUpdate(json(
                "{\"resource_version\":\"12\",\"scheduling\":{\"node_selector\":{\"a\":\"b\"}}}"));
        assertEquals(Map.of("resource_version", "12", "scheduling", Map.of("node_selector", Map.of("a", "b"))), map);

        Map<String, Object> clearAll = DeploymentValidator.validateUpdate(json("{\"resource_version\":\"1\",\"scheduling\":null}"));
        assertTrue(clearAll.containsKey("scheduling"));
        assertNull(clearAll.get("scheduling"));

        Map<String, Object> emptyAff = DeploymentValidator.validateUpdate(json(
                "{\"resource_version\":\"1\",\"scheduling\":{\"node_affinity\":{}}}"));
        @SuppressWarnings("unchecked")
        Map<String, Object> sched = (Map<String, Object>) emptyAff.get("scheduling");
        assertEquals(Map.of("node_affinity", Map.of()), sched);

        assertThrows(RequestValidationException.class, () -> DeploymentValidator.validateUpdate(json("{\"replicas\":2}")));
        assertThrows(RequestValidationException.class, () -> DeploymentValidator.validateUpdate(json("{\"resource_version\":\"\",\"replicas\":2}")));
        assertThrows(RequestValidationException.class, () -> DeploymentValidator.validateUpdate(json("{\"resource_version\":\"1\",\"replicas\":null}")));
        assertThrows(RequestValidationException.class, () -> DeploymentValidator.validateUpdate(json("{\"resource_version\":\"1\",\"image\":null}")));
        assertThrows(RequestValidationException.class, () -> DeploymentValidator.validateUpdate(json("{\"resource_version\":\"1\",\"requests\":null}")));
        assertThrows(RequestValidationException.class, () -> DeploymentValidator.validateUpdate(json("{\"resource_version\":\"1\",\"limits\":{\"cpu\":\"500m\"},\"requests\":{\"cpu\":\"2\"}}")));
        assertDoesNotThrow(() -> DeploymentValidator.validateUpdate(json("{\"resource_version\":\"1\",\"replicas\":0,\"image\":\"a b\"}")));
    }
}
