package dev.temporalwork.manager;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import static dev.temporalwork.manager.JsonValues.*;

final class WorkerPackage {
    static final String MANIFEST = "worker-package.json";
    private static final Pattern JSLT_IMPORT = Pattern.compile("\\bimport\\s+\"([^\"\\r\\n]+)\"");

    private WorkerPackage() {}

    static Map<String, byte[]> buildAll(UUID id, int version, ScenarioStore.Revision revision,
                                       ObjectNode connections, ReleaseBuilder settings, ObjectNode trustedPins)
            throws IOException {
        var source = ScenarioBundle.read(revision.source(), false);
        settings.includeProfileResources(source);
        var entries = new LinkedHashSet<String>();
        Path root = Files.createTempDirectory("worker-package-graph-");
        try {
            ScenarioBundle.write(root, source);
            checkChildGraph(root, source, revision.entry(), entries, new LinkedHashSet<>());
        } finally {
            ScenarioBundle.purge(root);
        }
        var result = new LinkedHashMap<String, byte[]>();
        for (String entry : entries) {
            result.put(entry, build(id, version, source, entry, connections,
                    settings.configuredStartSchema(entry), trustedPins));
        }
        return result;
    }

    static byte[] build(UUID id, int version, ScenarioStore.Revision revision, String selectedEntry,
                        ObjectNode connectionOverrides, String defaultStartSchema) throws IOException {
        var source = ScenarioBundle.read(revision.source(), false);
        return build(id, version, source, selectedEntry == null ? revision.entry() : selectedEntry,
                connectionOverrides, defaultStartSchema, null);
    }

    private static byte[] build(UUID id, int version, Map<String, byte[]> source, String selectedEntry,
                                ObjectNode connectionOverrides, String defaultStartSchema, ObjectNode trustedPins)
            throws IOException {
        String entry = ScenarioBundle.entry(selectedEntry);
        byte[] yaml = source.get(entry);
        if (yaml == null) throw new ManagerError(404, "Scenario not found in the saved version: " + entry);
        Path root = Files.createTempDirectory("worker-package-");
        try {
            ScenarioBundle.write(root, source);
            var scenario = Documents.readYaml(root.resolve(entry));
            var pipeline = object(scenario.path("pipeline"), "pipeline");
            requiredText(pipeline, "name");
            var activityNames = new LinkedHashSet<String>();
            collectActivities(array(pipeline.path("steps"), "pipeline.steps"), activityNames);

            var artifact = new LinkedHashMap<String, byte[]>();
            artifact.put(entry, yaml);
            var manifest = JSON.objectNode()
                    .put("format", trustedPins == null ? "temporal-work-scenario-1" : "temporal-work-scenario-2")
                    .put("entry", entry).put("task-queue", queue(id, version, entry));
            var selectedPins = trustedPins == null ? null : manifest.putObject("plugins");
            var configurationSchemas = selectedPins == null ? null : manifest.putObject("configuration-schemas");
            if (configurationSchemas != null) manifest.put("activity-contract-version", 1);
            if (selectedPins != null) {
                checkStepSecrets(pipeline.path("steps"), entry);
                for (var activity : scenario.path("activities").properties()) {
                    rejectInlineCredentials(activity.getValue().path("config"), entry + ".activities." + activity.getKey());
                }
            }
            checkChildGraph(root, source, entry, new LinkedHashSet<>(), new LinkedHashSet<>());
            var childQueues = manifest.putObject("child-queues");
            for (var child : optionalObject(scenario, "workflows").properties()) {
                String relative = childEntry(entry, child.getValue(), source);
                childQueues.put(child.getKey(), queue(id, version, relative));
            }

            var catalog = section(root, source, "catalog");
            var bindings = section(root, source, "bindings");
            var schemas = section(root, source, "schemas");
            var selectedCatalog = JSON.objectNode();
            var selectedBindings = JSON.objectNode();
            var selectedSchemas = JSON.objectNode();
            var connections = manifest.putObject("connections");
            String startSchema = text(scenario, "start-context-schema", defaultStartSchema);
            if (startSchema != null) manifest.put("start-context-schema", startSchema);
            includeSchema(startSchema, schemas, selectedSchemas);
            for (String activity : activityNames) {
                String reference = text(bindings, activity, catalog.has(activity) ? activity : activity + "@1");
                var definition = object(catalog.path(reference), "Missing catalog operation " + reference + " for " + activity);
                try {
                    ActivityConfiguration.validate(reference, definition);
                } catch (IllegalArgumentException failure) {
                    throw new ManagerError(422, failure.getMessage());
                }
                if (selectedPins != null) {
                    var schema = OperationContracts.configuration(definition.path("kind").asText());
                    if (schema.isObject()) configurationSchemas.set(reference, schema);
                    rejectInlineCredentials(definition, reference);
                    if (definition.has("transport")) rejectInlineCredentials(definition.path("transport"), reference + ".transport");
                    String pluginId = requiredText(definition, "plugin");
                    var pin = object(trustedPins.path(pluginId), "Missing trusted catalog pin for " + pluginId);
                    selectedPins.putObject(pluginId)
                            .put("version", requiredText(pin, "version")).put("sha256", requiredText(pin, "sha256"));
                }
                selectedBindings.put(activity, reference);
                selectedCatalog.set(reference, definition);
                String connection = text(definition, "connection", null);
                if (connection != null && connectionOverrides.has(connection)) {
                    var configured = connectionOverrides.get(connection);
                    if (selectedPins != null) rejectInlineCredentials(configured, "connection " + connection);
                    connections.set(connection, configured);
                }
                for (var property : definition.properties()) {
                    if (property.getKey().endsWith("-schema")) {
                        includeSchema(requiredText(definition, property.getKey()), schemas, selectedSchemas);
                    }
                }
                includeResources(definition, root, source, artifact);
            }
            artifact.put(MANIFEST, Documents.JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest));
            artifact.put("java-catalog.yaml", Documents.JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(selectedCatalog));
            artifact.put("bindings.yaml", Documents.JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(selectedBindings));
            artifact.put("java-schemas.yaml", Documents.JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(selectedSchemas));
            if (artifact.values().stream().mapToLong(bytes -> bytes.length).sum() > ScenarioBundle.SOURCE_LIMIT) {
                throw new ManagerError(413, "Worker package exceeds the scenario ZIP size limit");
            }
            return ScenarioBundle.zip(artifact);
        } finally {
            ScenarioBundle.purge(root);
        }
    }

    private static void checkChildGraph(Path root, Map<String, byte[]> source, String entry, Set<String> visited,
                                        Set<String> stack) throws IOException {
        if (stack.size() >= 24 || !stack.add(entry)) {
            throw new IllegalArgumentException("Circular or too deep child scenario: " + entry);
        }
        if (visited.add(entry)) {
            var scenario = Documents.readYaml(root.resolve(entry));
            object(scenario.path("pipeline"), "pipeline in " + entry);
            for (var child : optionalObject(scenario, "workflows").properties()) {
                checkChildGraph(root, source, childEntry(entry, child.getValue(), source), visited, stack);
            }
        }
        stack.remove(entry);
    }

    private static String childEntry(String entry, JsonNode declaration, Map<String, byte[]> source) {
        Path target = Path.of(requiredText(declaration, "scenario"));
        if (target.isAbsolute()) throw new IllegalArgumentException("Child scenario paths must be relative");
        String relative = ScenarioBundle.entry(Path.of(entry).resolveSibling(target).normalize().toString());
        if (!source.containsKey(relative)) throw new IllegalArgumentException("Child scenario is absent from the saved version: " + relative);
        return relative;
    }

    static String queue(UUID id, int version, String entry) {
        String digest = ScenarioStore.digest(entry.getBytes(StandardCharsets.UTF_8));
        return "scenario-" + id + "-zip-v" + version + "-" + digest.substring(0, 16);
    }

    private static ObjectNode section(Path root, Map<String, byte[]> source, String name) throws IOException {
        for (String candidate : new String[]{"java-" + name + ".yaml", "java-" + name + ".yml", name + ".yaml", name + ".yml"}) {
            if (source.containsKey(candidate)) return Documents.readYaml(root.resolve(candidate));
        }
        var nested = source.keySet().stream().filter(path -> Path.of(path).getFileName().toString()
                .matches("(?:java-)?" + name + "\\.ya?ml")).toList();
        if (nested.size() > 1) throw new IllegalArgumentException("Multiple " + name + " documents in the saved bundle");
        return nested.isEmpty() ? JSON.objectNode() : Documents.readYaml(root.resolve(nested.getFirst()));
    }

    private static void collectActivities(JsonNode steps, Set<String> names) {
        for (JsonNode step : steps) {
            switch (text(step, "type", "sequential")) {
                case "sequential" -> names.add(requiredText(step, "activity"));
                case "parallel" -> {
                    for (JsonNode activity : step.path("activities")) names.add(requiredText(activity, "activity"));
                }
                case "iterator" -> collectActivities(step.path("steps"), names);
                case "subflow" -> collectActivities(step.path("on_error").path("steps"), names);
                case "conditional" -> {
                    var branches = step.path("branches");
                    if (branches.isEmpty() && "on_failure".equals(step.path("condition").asText()) && step.has("activity")) {
                        names.add(requiredText(step, "activity"));
                    }
                    for (var branch : branches) collectActivities(branch.path("steps"), names);
                    collectActivities(step.path("default").path("steps"), names);
                }
                default -> { }
            }
        }
    }

    private static void checkStepSecrets(JsonNode steps, String path) {
        for (var step : steps) {
            String name = path + "." + step.path("name").asText("step");
            rejectInlineCredentials(step.path("config"), name + ".config");
            checkStepSecrets(step.path("steps"), name);
            checkStepSecrets(step.path("activities"), name);
            checkStepSecrets(step.path("on_error").path("steps"), name);
            checkStepSecrets(step.path("default").path("steps"), name);
            for (var branch : step.path("branches")) checkStepSecrets(branch.path("steps"), name);
        }
    }

    private static void rejectInlineCredentials(JsonNode configuration, String path) {
        for (String key : Set.of("password", "smtp-password", "api-key", "token", "bearer-token", "sasl-jaas-config",
                "ssl-truststore-password", "secret-access-key", "client-secret")) {
            if (configuration.has(key)) {
                throw new IllegalArgumentException(path + "." + key + " requires an account or a secret reference");
            }
        }
        for (var header : configuration.path("headers").properties()) {
            String name = header.getKey().toLowerCase(java.util.Locale.ROOT);
            if (Set.of("authorization", "proxy-authorization", "x-api-key", "api-key", "cookie").contains(name)) {
                throw new IllegalArgumentException(path + ".headers." + header.getKey() + " requires a secret reference");
            }
        }
    }

    private static void includeSchema(String reference, ObjectNode schemas, ObjectNode selected) {
        if (reference != null && schemas.has(reference)) selected.set(reference, schemas.get(reference));
    }

    private static void includeResources(JsonNode definition, Path root, Map<String, byte[]> source,
                                         Map<String, byte[]> artifact) throws IOException {
        if (definition.isTextual()) {
            includeResource(definition.asText(), root, source, artifact);
        } else if (definition.isContainerNode()) {
            for (JsonNode child : definition) includeResources(child, root, source, artifact);
        }
    }

    private static void includeResource(String path, Path root, Map<String, byte[]> source,
                                        Map<String, byte[]> artifact) throws IOException {
        String name = path.startsWith("./") ? path.substring(2) : path;
        if (!source.containsKey(name) || artifact.containsKey(name) || name.equals(MANIFEST)) return;
        if (name.matches("(?i).+\\.ya?ml") && Documents.readYaml(root.resolve(name)).has("pipeline")) return;
        byte[] contents = source.get(name);
        artifact.put(name, contents);
        if (name.endsWith(".jslt")) {
            var imports = JSLT_IMPORT.matcher(new String(contents, StandardCharsets.UTF_8));
            while (imports.find()) includeResource(imports.group(1), root, source, artifact);
        }
    }
}
