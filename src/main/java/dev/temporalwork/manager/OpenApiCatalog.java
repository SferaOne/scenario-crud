package dev.temporalwork.manager;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static dev.temporalwork.manager.JsonValues.JSON;
import static dev.temporalwork.manager.ScenarioApi.OpenApiOperation;
import static dev.temporalwork.manager.ScenarioApi.OpenApiPreview;

final class OpenApiCatalog {
    private static final int DOCUMENT_LIMIT = 4 * 1024 * 1024;
    private static final int CONTRACTS_LIMIT = 12 * 1024 * 1024;
    private static final int OPERATION_LIMIT = 1000;
    private static final YAMLMapper YAML = YAMLMapper.builder(YAMLFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(120).build())
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final List<String> METHODS = List.of("get", "post", "put", "patch", "delete", "head", "options");
    private static final Set<String> SCHEMA_MAPS = Set.of("properties", "patternProperties", "$defs", "definitions", "dependentSchemas");
    private static final Set<String> SCHEMA_CHILDREN = Set.of("items", "prefixItems", "contains", "additionalProperties",
            "unevaluatedProperties", "propertyNames", "allOf", "anyOf", "oneOf", "not", "if", "then", "else",
            "unevaluatedItems", "additionalItems");
    private static final Set<String> REBUILT_KEYS = Set.of("$id", "$schema", "$ref", "nullable");
    private final JsonNode document;
    private final boolean legacy;

    record ImportPlan(OpenApiPreview preview, Map<String, ObjectNode> methods) {}

    private OpenApiCatalog(JsonNode document, boolean legacy) {
        this.document = document;
        this.legacy = legacy;
    }

    static ImportPlan parse(String source) {
        if (source == null || source.isBlank()) throw new IllegalArgumentException("OpenAPI source is required");
        if (source.getBytes(StandardCharsets.UTF_8).length > DOCUMENT_LIMIT) {
            throw new ManagerError(413, "OpenAPI document exceeds 4 MiB");
        }
        try {
            var document = YAML.readTree(source);
            if (document == null) throw new IllegalArgumentException("OpenAPI document is empty");
            String version = document.path("openapi").asText("");
            if (!version.matches("3\\.[01]\\.\\d+.*") || !document.path("paths").isObject()) {
                throw new IllegalArgumentException("Expected OpenAPI 3.0 or 3.1 with a paths object");
            }
            return new OpenApiCatalog(document, version.startsWith("3.0.")).operations();
        } catch (JsonProcessingException failure) {
            throw new IllegalArgumentException("Invalid OpenAPI document: " + failure.getOriginalMessage(), failure);
        }
    }

    private ImportPlan operations() {
        String declaredServer = document.path("servers").path(0).path("url").asText("");
        String origin = "";
        String prefix = "";
        if (!declaredServer.isBlank() && !declaredServer.contains("{")) {
            URI uri = URI.create(declaredServer);
            if (uri.getHost() != null && uri.getUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null
                    && ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))) {
                origin = uri.getScheme() + "://" + uri.getRawAuthority();
                prefix = uri.getRawPath();
            } else if (declaredServer.startsWith("/") && !declaredServer.startsWith("//")
                    && uri.getRawQuery() == null && uri.getRawFragment() == null) {
                prefix = uri.getRawPath();
            }
        }
        prefix = prefix.replaceFirst("/+$", "");
        var operations = new ArrayList<OpenApiOperation>();
        var settings = new LinkedHashMap<String, ObjectNode>();
        long total = 0;
        for (var entry : document.path("paths").properties()) {
            if (!entry.getKey().startsWith("/")) continue;
            var path = resolveObject(entry.getValue());
            for (String method : METHODS) {
                var operation = path.path(method);
                if (!operation.isObject()) continue;
                if (settings.size() >= OPERATION_LIMIT) throw new ManagerError(413, "OpenAPI contains more than 1000 HTTP operations");
                String url = prefix + entry.getKey();
                String name = alias(operation.path("operationId").asText(method + "-" + entry.getKey()), method, settings);
                String verb = method.toUpperCase(Locale.ROOT);
                var definition = JSON.objectNode().put("method", verb).put("url", url);
                var contracts = definition.putObject("contracts");
                var params = new LinkedHashMap<String, ObjectNode>();
                parameters(path.path("parameters"), params);
                parameters(operation.path("parameters"), params);
                contracts.putArray("parameters").addAll(params.values());
                var request = mediaSchemas(operation.path("requestBody"));
                selectJson(request).ifPresent(schema -> contracts.set("request", schema));
                contracts.set("requestMedia", otherMedia(request));
                var responses = contracts.putObject("responses");
                var responseMedia = contracts.putObject("responseMedia");
                var codes = new ArrayList<String>();
                for (var reply : operation.path("responses").properties()) {
                    var media = mediaSchemas(reply.getValue());
                    if (media.isEmpty()) continue;
                    codes.add(reply.getKey());
                    selectJson(media).ifPresent(schema -> responses.set(reply.getKey(), schema));
                    var other = otherMedia(media);
                    if (!other.isEmpty()) responseMedia.set(reply.getKey(), other);
                }
                total += definition.toString().length();
                if (total > CONTRACTS_LIMIT) throw new ManagerError(413, "Generated OpenAPI contracts exceed the size limit");
                settings.put(name, definition);
                var requestTypes = new ArrayList<String>();
                request.fieldNames().forEachRemaining(requestTypes::add);
                operations.add(new OpenApiOperation(name, verb, url, requestTypes, codes));
            }
        }
        if (operations.isEmpty()) throw new IllegalArgumentException("OpenAPI contains no supported HTTP methods");
        return new ImportPlan(new OpenApiPreview(document.path("info").path("title").asText(""), origin, operations), settings);
    }

    private void parameters(JsonNode source, Map<String, ObjectNode> params) {
        if (!source.isArray()) return;
        for (var raw : source) {
            var param = resolveObject(raw);
            String name = param.path("name").asText("");
            String location = param.path("in").asText("");
            if (name.isBlank() || location.isBlank()) continue;
            var value = JSON.objectNode().put("name", name).put("in", location)
                    .put("required", location.equals("path") || param.path("required").asBoolean());
            var schema = param.path("schema");
            if (isSchema(schema)) value.set("schema", new Schema().normalize(schema));
            params.put(location + ":" + name, value);
        }
    }

    private ObjectNode mediaSchemas(JsonNode value) {
        var result = JSON.objectNode();
        for (var entry : resolveObject(value).path("content").properties()) {
            var schema = entry.getValue().path("schema");
            if (isSchema(schema)) result.set(entry.getKey(), new Schema().normalize(schema));
        }
        return result;
    }

    private static java.util.Optional<JsonNode> selectJson(ObjectNode media) {
        if (media.has("application/json")) return java.util.Optional.of(media.get("application/json"));
        return media.properties().stream().filter(entry -> entry.getKey().endsWith("+json")).map(Map.Entry::getValue).findFirst();
    }

    private static ObjectNode otherMedia(ObjectNode media) {
        var result = JSON.objectNode();
        for (var entry : media.properties()) {
            if (!entry.getKey().equals("application/json") && !entry.getKey().endsWith("+json")) {
                result.set(entry.getKey(), entry.getValue());
            }
        }
        return result;
    }

    private static String alias(String value, String fallback, Map<String, ObjectNode> methods) {
        String stem = value.replaceAll("[^a-zA-Z0-9_.-]+", "-").replaceFirst("^[^a-zA-Z0-9]+", "");
        if (stem.isEmpty()) stem = fallback;
        if (stem.length() > 72) stem = stem.substring(0, 72);
        String result = stem;
        for (int suffix = 2; methods.containsKey(result); suffix++) result = stem + "-" + suffix;
        return result;
    }

    private JsonNode resolveObject(JsonNode value) {
        Set<String> seen = new LinkedHashSet<>();
        while (value.path("$ref").isTextual()) {
            String ref = value.path("$ref").textValue();
            if (seen.size() >= 120 || !seen.add(ref)) throw new IllegalArgumentException("Cyclic OpenAPI object reference: " + ref);
            value = reference(ref);
        }
        return value;
    }

    private JsonNode reference(String ref) {
        if (!ref.startsWith("#/")) throw new IllegalArgumentException("Only local OpenAPI references are supported: " + ref);
        // Decode the URI fragment before interpreting JSON Pointer escapes.
        String pointer = URI.create(ref).getFragment();
        var target = document.at(pointer);
        if (target.isMissingNode()) throw new IllegalArgumentException("OpenAPI reference not found: " + ref);
        return target;
    }

    private static boolean isSchema(JsonNode node) {
        return node.isObject() || node.isBoolean();
    }

    private final class Schema {
        private final Map<String, String> refs = new LinkedHashMap<>();
        private final ObjectNode definitions = JSON.objectNode();
        private int nodes;

        JsonNode normalize(JsonNode source) {
            var result = rewrite(source, 0);
            if (result instanceof ObjectNode object && !definitions.isEmpty()) {
                var root = object.withObjectProperty("$defs");
                definitions.properties().forEach(entry -> root.set(entry.getKey(), entry.getValue()));
            }
            return result;
        }

        private JsonNode rewrite(JsonNode source, int depth) {
            if (depth > 120 || ++nodes > 20_000) throw new IllegalArgumentException("OpenAPI schema is too complex");
            if (source.isArray()) {
                var result = JSON.arrayNode();
                source.forEach(child -> result.add(rewrite(child, depth + 1)));
                return result;
            }
            if (!source.isObject()) return source;
            var result = JSON.objectNode();
            for (var entry : source.properties()) {
                String key = entry.getKey();
                var value = entry.getValue();
                if (REBUILT_KEYS.contains(key)) continue;
                if (SCHEMA_MAPS.contains(key) && value.isObject()) {
                    var map = result.putObject(key);
                    value.properties().forEach(child -> map.set(child.getKey(), rewrite(child.getValue(), depth + 1)));
                } else {
                    result.set(key, SCHEMA_CHILDREN.contains(key) ? rewrite(value, depth + 1) : value);
                }
            }
            if (source.path("$ref").isTextual()) {
                String ref = source.path("$ref").textValue();
                String key = refs.get(ref);
                if (key == null) {
                    var target = reference(ref);
                    if (!isSchema(target)) throw new IllegalArgumentException("OpenAPI reference must point to a schema: " + ref);
                    key = "openApiRef" + (refs.size() + 1);
                    while (source.path("$defs").has(key)) key += "_";
                    refs.put(ref, key);
                    definitions.set(key, rewrite(target, depth + 1));
                }
                result.put("$ref", "#/$defs/" + key);
            }
            if (legacy && source.path("nullable").asBoolean(false) && source.path("type").isTextual()) {
                result.putArray("type").add(source.path("type").textValue()).add("null");
            }
            if (legacy) {
                exclusiveLimit(result, "exclusiveMinimum", "minimum");
                exclusiveLimit(result, "exclusiveMaximum", "maximum");
            }
            return result;
        }

        private void exclusiveLimit(ObjectNode result, String exclusive, String inclusive) {
            if (!result.path(exclusive).isBoolean()) return;
            boolean enabled = result.remove(exclusive).asBoolean();
            if (enabled && result.path(inclusive).isNumber()) result.set(exclusive, result.remove(inclusive));
        }
    }
}
