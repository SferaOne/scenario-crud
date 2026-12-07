package dev.temporalwork.manager;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

public final class JsonValues {
    public static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    private JsonValues() {}

    public static String requiredText(JsonNode node, String key) {
        JsonNode value = node.path(key);
        if (!value.isTextual() || value.textValue().isBlank()) {
            throw new IllegalArgumentException(key + " must be a non-empty string");
        }
        return value.textValue();
    }

    public static String text(JsonNode node, String key, String fallback) {
        return node.has(key) ? requiredText(node, key) : fallback;
    }

    public static ObjectNode object(JsonNode value, String label) {
        if (!value.isObject()) {
            throw new IllegalArgumentException(label + " must be an object");
        }
        return (ObjectNode) value;
    }

    public static ObjectNode optionalObject(JsonNode node, String key) {
        return node.has(key) ? object(node.path(key), key) : JSON.objectNode();
    }

    public static ArrayNode array(JsonNode value, String label) {
        if (!value.isArray()) {
            throw new IllegalArgumentException(label + " must be an array");
        }
        return (ArrayNode) value;
    }

}
