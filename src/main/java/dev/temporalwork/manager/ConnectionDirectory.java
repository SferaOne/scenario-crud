package dev.temporalwork.manager;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.temporalwork.manager.JsonValues.*;

final class ConnectionDirectory {
    private static final Map<String, String> CONNECTION_KEYS = Map.of(
            "http", "base-url", "grpc", "target", "kafka", "bootstrap-servers",
            "nats", "servers", "mail", "delivery", "rabbitmq", "host", "redis", "servers");
    private static final Map<String, List<String>> CONNECTION_FIELDS = Map.of(
            "http", List.of("base-url", "bearer-token-env", "api-key-env", "connect-timeout-seconds"),
            "grpc", List.of("target", "plaintext"),
            "kafka", List.of("bootstrap-servers", "security-protocol", "sasl-mechanism", "sasl-jaas-env", "client-id", "compression-type", "ssl-truststore-location", "ssl-truststore-type", "ssl-truststore-password-env"),
            "nats", List.of("servers", "token-env", "connect-timeout-seconds"),
            "rabbitmq", List.of("host", "port", "virtual-host", "tls", "connect-timeout-ms", "heartbeat-seconds", "username-env", "password-env"),
            "redis", List.of("servers", "redis-mode", "database", "tls", "timeout-ms", "username-env", "password-env"),
            "mail", List.of("delivery", "host", "port", "security", "from", "to", "from-env", "to-env", "username-env", "password-env", "account", "timeout-ms"));
    private static final Map<String, List<String>> METHOD_FIELDS = Map.of(
            "http", List.of("method", "url"), "grpc", List.of("descriptor-set", "service", "method"),
            "kafka", List.of("topic"), "nats", List.of("subject", "mode"));
    private static final Set<String> VERBS = Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");
    private final ObjectNode defaults;

    ConnectionDirectory(ObjectNode defaults) {
        this.defaults = defaults;
    }

    boolean hasDefault(String name) {
        return defaults.has(name);
    }

    ObjectNode snapshot(ObjectNode overrides) {
        var result = defaults.deepCopy();
        overrides.properties().forEach(entry -> {
            String name = entry.getKey();
            var connection = result.has(name) ? object(result.get(name), name) : result.putObject(name);
            connection.setAll(object(entry.getValue(), name));
        });
        return result;
    }

    ObjectNode listing(ObjectNode overrides, ObjectNode methods, boolean writable) {
        var result = JSON.objectNode().put("writable", writable);
        var connections = result.putArray("connections");
        snapshot(overrides).properties().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            String name = entry.getKey();
            var definition = object(entry.getValue(), name);
            String type = type(definition);
            var item = connections.addObject().put("name", name).put("type", type);
            item.put("overridden", overrides.has(name));
            var visible = item.putObject("settings");
            for (String key : CONNECTION_FIELDS.getOrDefault(type, List.of())) {
                JsonNode value = definition.get(key);
                if (value != null && (!key.equals("base-url") || httpUrl(value.asText()))
                        && (!key.equals("servers") || !value.asText().contains("@"))) {
                    visible.set(key, value);
                }
            }
            if (visible.has("base-url")) item.set("base_url", visible.get("base-url"));
            var serviceMethods = item.putArray("methods");
            methods.path(name).properties().forEach(method ->
                    serviceMethods.addObject().put("name", method.getKey()).set("settings", method.getValue()));
        });
        return result;
    }

    ObjectNode validateConnection(String name, ScenarioApi.SetConnection request, ObjectNode overrides) {
        validateAlias(name);
        String requestedType = request.type();
        ObjectNode settings = request.settings();
        if (request.baseUrl() != null && settings == null && (requestedType == null || requestedType.equals("http"))) {
            requestedType = "http";
            settings = overrides.path(name) instanceof ObjectNode current ? current.deepCopy() : JSON.objectNode();
            settings.put("base-url", request.baseUrl());
        } else if (request.baseUrl() != null) {
            throw new IllegalArgumentException("Use either base_url or type and settings");
        }
        if (requestedType == null || !CONNECTION_FIELDS.containsKey(requestedType) || settings == null) {
            throw new IllegalArgumentException("A supported service type and settings are required");
        }
        var existing = snapshot(overrides).get(name);
        if (existing != null && !type(existing).equals(requestedType)) {
            throw new IllegalArgumentException("The type of an existing service cannot be changed");
        }
        validateFields(settings, CONNECTION_FIELDS.get(requestedType));
        var effective = defaults.path(name) instanceof ObjectNode profile ? profile.deepCopy() : JSON.objectNode();
        effective.setAll(settings);
        String endpoint = required(effective, CONNECTION_KEYS.get(requestedType));
        switch (requestedType) {
            case "http" -> {
                if (!httpUrl(endpoint)) throw new IllegalArgumentException("base-url must be an HTTP(S) URL without credentials, query or fragment");
            }
            case "kafka" -> {
                if (settings.has("compression-type")) {
                    requireOption(required(settings, "compression-type"),
                            Set.of("none", "gzip", "snappy", "lz4", "zstd"), "compression-type");
                }
            }
            case "nats" -> {
                if (endpoint.contains("@")) throw new IllegalArgumentException("Use token-env for NATS credentials");
            }
            case "rabbitmq" -> {
                if (effective.has("username-env") != effective.has("password-env")) {
                    throw new IllegalArgumentException("username-env and password-env must be supplied together");
                }
            }
            case "redis" -> {
                String mode = text(effective, "redis-mode", "standalone");
                requireOption(mode, Set.of("standalone", "cluster"), "redis-mode");
                String[] servers = endpoint.split(",", -1);
                for (String server : servers) {
                    var uri = URI.create("redis://" + server.strip());
                    if (uri.getHost() == null || uri.getPort() < 1 || uri.getPort() > 65535
                            || uri.getUserInfo() != null || !uri.getRawPath().isEmpty()
                            || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                        throw new IllegalArgumentException("Redis servers must use host:port");
                    }
                }
                if (mode.equals("standalone") && servers.length != 1
                        || mode.equals("cluster") && effective.path("database").asInt() != 0) {
                    throw new IllegalArgumentException("Redis standalone needs one server and Redis Cluster requires database 0");
                }
                settings.put("redis-mode", mode);
            }
            case "mail" -> {
                if (settings.has("account")) ActivityConfiguration.validateAccount(required(settings, "account"));
                requireOption(endpoint, Set.of("smtp", "file"), "delivery");
                validateMailAddress(effective, "from");
                validateMailAddress(effective, "to");
                if (endpoint.equals("smtp")) required(effective, "host");
                if (settings.has("security")) requireOption(required(settings, "security"), Set.of("starttls", "tls", "none"), "security");
                if (effective.has("username-env") != effective.has("password-env")) {
                    throw new IllegalArgumentException("username-env and password-env must be supplied together");
                }
            }
            default -> { }
        }
        return settings;
    }

    void validateMethod(String name, ObjectNode settings, ObjectNode overrides) {
        var service = snapshot(overrides).get(name);
        if (service == null) throw new ManagerError(404, "Service not found");
        String type = type(service);
        var fields = METHOD_FIELDS.get(type);
        if (fields == null) throw new IllegalArgumentException("This service type has no catalog methods");
        var transport = settings.deepCopy();
        var contracts = transport.remove("contracts");
        if (contracts != null) {
            if (!type.equals("http") || !contracts.isObject()) {
                throw new IllegalArgumentException("contracts must be an object on an HTTP method");
            }
            validateContractReferences(contracts);
        }
        validateFields(transport, fields);
        for (String field : fields) if (!field.equals("mode")) required(settings, field);
        if (type.equals("http")) {
            requireOption(required(settings, "method"), VERBS, "method");
            String url = required(settings, "url");
            if (!url.startsWith("/") || url.startsWith("//") || url.contains("?") || url.contains("#")) {
                throw new IllegalArgumentException("url must be an HTTP path without authority, query or fragment");
            }
            URI.create(url.replaceAll("\\{[a-zA-Z_][a-zA-Z_0-9]*}", "value"));
        }
        if (type.equals("nats") && settings.has("mode")) {
            requireOption(required(settings, "mode"), Set.of("core", "jetstream"), "mode");
        }
    }

    private static void validateContractReferences(JsonNode node) {
        if (node.isObject()) {
            for (String key : List.of("$ref", "$dynamicRef", "$recursiveRef")) {
                if (node.has(key) && (!node.path(key).isTextual() || !node.path(key).asText().startsWith("#"))) {
                    throw new IllegalArgumentException("Contract references must stay within the local schema");
                }
            }
        }
        node.elements().forEachRemaining(ConnectionDirectory::validateContractReferences);
    }

    private static void validateFields(ObjectNode settings, List<String> fields) {
        settings.properties().forEach(entry -> {
            String key = entry.getKey();
            var value = entry.getValue();
            if (!fields.contains(key)) throw new IllegalArgumentException("Unsupported setting: " + key);
            boolean valid = switch (key) {
                case "username-env", "password-env", "from-env", "to-env", "sasl-jaas-env", "ssl-truststore-password-env",
                     "api-key-env", "bearer-token-env", "token-env" ->
                        value.isTextual() && value.textValue().matches("[A-Za-z_][A-Za-z0-9_]*");
                case "heartbeat-seconds" -> value.isIntegralNumber() && value.canConvertToInt() && value.asInt() >= 0 && value.asInt() <= 65535;
                case "database" -> value.isIntegralNumber() && value.canConvertToInt() && value.asInt() >= 0;
                case "plaintext", "tls" -> value.isBoolean();
                case "timeout-ms", "connect-timeout-ms", "connect-timeout-seconds" -> value.isIntegralNumber() && value.canConvertToInt() && value.asInt() >= 1;
                case "port" -> value.isIntegralNumber() && value.canConvertToInt() && value.asInt() >= 1 && value.asInt() <= 65535;
                default -> value.isTextual() && !value.asText().isBlank() && value.asText().length() <= 2000;
            };
            if (!valid) throw new IllegalArgumentException("Invalid setting: " + key);
        });
    }

    private static void validateMailAddress(ObjectNode settings, String field) {
        String environment = field + "-env";
        if (settings.has(environment) && settings.has(field)) {
            throw new IllegalArgumentException("Use " + field + " or " + environment);
        }
        if (settings.has(environment) || settings.has(field)) {
            required(settings, settings.has(environment) ? environment : field);
        }
    }

    private static String required(ObjectNode definition, String key) {
        String value = text(definition, key, "");
        if (value.isBlank()) throw new IllegalArgumentException(key + " is required");
        return value;
    }

    private static void requireOption(String value, Set<String> options, String key) {
        if (!options.contains(value)) throw new IllegalArgumentException("Unsupported " + key + ": " + value);
    }

    static void validateAlias(String alias) {
        if (!alias.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,79}")) {
            throw new IllegalArgumentException("Invalid catalog alias");
        }
    }

    static boolean httpUrl(String value) {
        try {
            URI uri = URI.create(value);
            return ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                    && uri.getHost() != null && uri.getUserInfo() == null && uri.getRawQuery() == null
                    && uri.getRawFragment() == null
                    && (uri.getPort() == -1 || uri.getPort() >= 1 && uri.getPort() <= 65535);
        } catch (IllegalArgumentException failure) {
            return false;
        }
    }

    private static String type(JsonNode definition) {
        if (definition.has("redis-mode")) return "redis";
        for (String type : List.of("http", "mail", "grpc", "kafka", "rabbitmq", "nats")) {
            if (definition.has(CONNECTION_KEYS.get(type))) return type;
        }
        return "other";
    }
}
