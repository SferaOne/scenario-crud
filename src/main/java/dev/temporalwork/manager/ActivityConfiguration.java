package dev.temporalwork.manager;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Set;
import java.util.regex.Pattern;

import static dev.temporalwork.manager.JsonValues.optionalObject;
import static dev.temporalwork.manager.JsonValues.text;

final class ActivityConfiguration {
    private static final Pattern PATH_PARAMETER = Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_]*)}");

    private static final Set<String> MAIL_TRANSPORT_FIELDS = Set.of(
            "delivery", "host", "port", "timeout-ms", "security", "username", "password", "username-env", "password-env");

    private ActivityConfiguration() {}

    static void validate(String reference, ObjectNode definition) {
        String kind = definition.path("kind").asText();
        if (kind.equals("mail")) {
            if (definition.has("account")) validateAccount(JsonValues.requiredText(definition, "account"));
            var connection = definition.path("connection");
            if (definition.has("transport")) {
                validateMailTransport(reference, definition);
            } else if (!connection.isTextual() || connection.textValue().isBlank()) {
                throw new IllegalArgumentException(reference + ": select a mail connection");
            }
            if (definition.has("message") && definition.has("message-transform")) {
                throw new IllegalArgumentException(reference + ": configure message or message-transform");
            }
            if (definition.has("message")) {
                var message = optionalObject(definition, "message");
                if (!message.path("subject").isTextual() || message.path("subject").asText().isBlank()
                        || !message.path("text").isTextual()) {
                    throw new IllegalArgumentException(reference + ": message.subject and message.text are required");
                }
            }
        }
        if (kind.equals("redis") || kind.equals("rabbitmq.publish")) {
            if (definition.path("connection").asText("").isBlank()) {
                throw new IllegalArgumentException(reference + ": select a connection");
            }
            if (kind.equals("redis")) {
                String command = definition.path("command").asText();
                if (!java.util.Set.of("get", "set").contains(command) || definition.path("key").asText("").isBlank()
                        || command.equals("set") && !definition.has("value")) {
                    throw new IllegalArgumentException(reference + ": configure Redis command, key and value for set");
                }
            } else if (definition.path("routing-key").asText("").isBlank() || !definition.has("payload")) {
                throw new IllegalArgumentException(reference + ": routing-key and payload are required");
            }
        }
        if (!kind.equals("http")) return;

        try {
            String url = definition.has("url") ? text(definition, "url", "") : text(definition, "path", "");
            var params = optionalObject(definition, "path-params");
            var placeholders = PATH_PARAMETER.matcher(url);
            while (placeholders.find()) {
                String name = placeholders.group(1);
                var value = params.path(name);
                if (value.isMissingNode() || value.isNull() || value.isTextual() && value.textValue().isBlank()) {
                    throw new IllegalArgumentException("path-params." + name + " is required for URL " + url);
                }
            }
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(reference + ": " + ex.getMessage(), ex);
        }
    }
    static void validateAccount(String value) {
        if (!value.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,79}")) {
            throw new IllegalArgumentException("SMTP account must use letters, digits, hyphens or underscores");
        }
    }

    private static void validateMailTransport(String reference, ObjectNode definition) {
        try {
            var transport = optionalObject(definition, "transport");
            if (definition.has("connection") ||
                    transport.properties().stream().anyMatch(field -> !MAIL_TRANSPORT_FIELDS.contains(field.getKey()))) {
                throw new IllegalArgumentException("transport accepts SMTP settings only and cannot be combined with connection");
            }
            String delivery = JsonValues.requiredText(transport, "delivery");
            if (!Set.of("smtp", "file").contains(delivery)) {
                throw new IllegalArgumentException("transport.delivery must be smtp or file");
            }
            if (delivery.equals("smtp")) JsonValues.requiredText(transport, "host");
            if (transport.has("username") || transport.has("password")) {
                JsonValues.requiredText(transport, "username");
                JsonValues.requiredText(transport, "password");
                if (transport.has("username-env") || transport.has("password-env")) {
                    throw new IllegalArgumentException("Use one SMTP credential format");
                }
            }
            if (transport.has("username-env") != transport.has("password-env")) {
                throw new IllegalArgumentException("SMTP username-env and password-env are required together");
            }
            for (String field : Set.of("username-env", "password-env")) {
                if (transport.has(field) && !JsonValues.requiredText(transport, field).matches("[A-Za-z_][A-Za-z0-9_]*")) {
                    throw new IllegalArgumentException(field + " must be an environment variable name");
                }
            }
            if (!Set.of("starttls", "tls", "none").contains(text(transport, "security", "starttls"))) {
                throw new IllegalArgumentException("transport.security must be starttls, tls or none");
            }
            for (String field : Set.of("port", "timeout-ms")) {
                var value = transport.get(field);
                if (value != null && (!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt() < 1
                        || field.equals("port") && value.asInt() > 65535)) {
                    throw new IllegalArgumentException("invalid transport." + field);
                }
            }
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(reference + ": " + ex.getMessage(), ex);
        }
    }

}
