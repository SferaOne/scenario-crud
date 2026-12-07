package dev.temporalwork.manager;



import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static dev.temporalwork.manager.JsonValues.*;

final class ReleaseBuilder {
    private final Path settingsPath;
    private final ObjectNode settings;
    private final ConnectionDirectory connections;
    private final WorkerExecutable worker;

    ReleaseBuilder(Path settingsPath, WorkerExecutable worker) throws IOException {
        this.settingsPath = settingsPath == null ? null : settingsPath.toAbsolutePath();
        this.settings = this.settingsPath == null ? JSON.objectNode() : Documents.readYaml(this.settingsPath);
        String connectionFile = text(settings, "connections-file", null);
        connections = new ConnectionDirectory(connectionFile == null ? optionalObject(settings, "connections")
                : Documents.readYaml(trustedFile(connectionFile)));
        this.worker = worker;
    }

    ConnectionDirectory connections() {
        return connections;
    }

    String configuredStartSchema(String entry) {
        return text(optionalObject(settings, "start-context-schemas"), entry, null);
    }

    void includeProfileResources(Map<String, byte[]> files) throws IOException {
        for (var asset : optionalObject(settings, "resources").properties()) {
            String destination = ScenarioBundle.path(asset.getKey());
            if (!destination.startsWith("resources/")) throw new IllegalArgumentException("Trusted resources must use resources/");
            if (files.containsKey(destination)) continue;
            Path file = trustedFile(asset.getValue().asText());
            if (Files.size(file) > ScenarioBundle.SOURCE_LIMIT) throw new IllegalArgumentException("Resource is too large: " + destination);
            files.put(destination, Files.readAllBytes(file));
        }
    }

    byte[] build(UUID id, int revision, ScenarioStore.Revision source, ObjectNode connectionOverrides) throws Exception {
        worker.requireAvailable();
        Map<String, byte[]> files = ScenarioBundle.read(source.source(), false);
        ScenarioBundle.entry(source.entry());
        if (!files.containsKey(source.entry())) throw new IllegalArgumentException("Entry is missing from the ZIP");
        includeProfileResources(files);
        Path staging = Files.createTempDirectory("scenario-validation-").toRealPath();
        try {
            ScenarioBundle.write(staging, files);
            return prepare(id, revision, source.entry(), files, staging, connections.snapshot(connectionOverrides));
        } catch (IllegalArgumentException | IOException failure) {
            throw new IllegalArgumentException(String.valueOf(failure.getMessage()).replace(staging + "/", ""), failure);
        } finally {
            ScenarioBundle.purge(staging);
        }
    }

    private byte[] prepare(UUID id, int revision, String entry, Map<String, byte[]> files, Path root,
                           ObjectNode trustedConnections) throws Exception {
        Map<Path, ObjectNode> scenarios = new LinkedHashMap<>();
        Map<String, Path> childQueues = new LinkedHashMap<>();
        scan(root, Documents.releaseFile(root, entry), scenarios, childQueues, new HashSet<>());
        ObjectNode catalog = firstDocument(root, "java-catalog.yaml", "catalog.yaml");
        ObjectNode schemas = firstDocument(root, "java-schemas.yaml", "schemas.yaml");
        ObjectNode overrides = firstDocument(root, "bindings.yaml");

        Map<Path, String> queues = new LinkedHashMap<>();
        for (Path path : scenarios.keySet()) queues.put(path, "scenario-" + id + "-v" + revision + "-" + (queues.size() + 1));
        ObjectNode queueOverrides = JSON.objectNode();
        childQueues.forEach((queue, path) -> queueOverrides.put(queue, queues.get(path)));

        var index = JSON.arrayNode();
        int number = 0;
        for (var scenario : scenarios.entrySet()) {
            String name = "managed-worker-" + ++number + ".yaml";
            String relative = root.relativize(scenario.getKey()).toString();
            ObjectNode manifest = manifest(scenario.getValue(), relative, queues.get(scenario.getKey()), worker.activities(scenario.getKey()),
                    queueOverrides, catalog, schemas, overrides, trustedConnections, files);
            byte[] bytes = Documents.JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest);
            files.put(name, bytes);
            index.add(name);
        }
        files.put(ScenarioBundle.INDEX, Documents.JSON.writeValueAsBytes(index));
        files.put(ScenarioBundle.WORKER_README, guide(index).getBytes(StandardCharsets.UTF_8));
        if (files.size() > 256) throw new IllegalArgumentException("Release contains too many files");
        ScenarioBundle.write(root, files);
        for (JsonNode name : index) {
            worker.validate(root.resolve(name.asText()));
        }
        return ScenarioBundle.zip(files);
    }

    private static String guide(JsonNode manifests) {
        var instructions = new StringBuilder("""
                Worker release
                ==============

                Extract the ZIP and keep the directory structure. Run the commands
                from the extracted directory with Java 21 and a compatible worker JAR.
                Set WORKER_JAR to the absolute path of that JAR, and TEMPORAL_ADDRESS
                and TEMPORAL_NAMESPACE for your Temporal instance. Set any environment
                variables referenced by the connections in the manifests.

                Start one worker per manifest, each in a separate terminal.
                --http-port 0 chooses a free local health-check port.

                """);
        for (JsonNode name : manifests) {
            instructions.append("java -jar \"$WORKER_JAR\" worker ").append(name.asText())
                    .append(" --http-port 0 --log-level info\n");
        }
        instructions.append("""

                managed-worker-1.yaml is the entry manifest. To start the process
                after the workers are ready, supply a unique workflow ID and input JSON:

                java -jar "$WORKER_JAR" start managed-worker-1.yaml WORKFLOW_ID /path/to/context.json
                """);
        return instructions.toString();
    }

    private ObjectNode manifest(ObjectNode scenario, String relative, String queue, Set<String> activities, ObjectNode queueOverrides,
                                ObjectNode catalog, ObjectNode schemas, ObjectNode overrides, ObjectNode trustedConnections,
                                Map<String, byte[]> files)
            throws IOException {
        var result = JSON.objectNode().put("scenario", relative).put("task-queue", queue);
        result.set("queue-overrides", queueOverrides);
        result.set("schemas", schemas);
        String inputSchema = text(scenario, "start-context-schema",
                configuredStartSchema(relative));
        if (inputSchema != null) result.put("start-context-schema", inputSchema);
        var connections = result.putObject("connections");
        var selected = result.putObject("catalog");
        var bindings = result.putObject("bindings");
        var plugins = result.putArray("plugins");
        var loaded = new HashSet<String>();
        for (String activity : activities) {
            String reference = text(overrides, activity, catalog.has(activity) ? activity : activity + "@1");
            ObjectNode definition = object(catalog.path(reference), "Missing catalog operation " + reference + " for " + activity);
            ActivityConfiguration.validate(reference, definition);
            String plugin = requiredText(definition, "plugin");
            if (loaded.add(plugin)) plugins.add(plugin(plugin, files));
            String connection = text(definition, "connection", null);
            if (connection != null) {
                connections.set(connection, object(trustedConnections.path(connection),
                        "Missing trusted connection " + connection));
            }
            selected.set(reference, definition);
            bindings.put(activity, reference);
        }
        return result;
    }

    private ObjectNode plugin(String name, Map<String, byte[]> files) throws IOException {
        if (!name.matches("[A-Za-z0-9_-]+")) throw new IllegalArgumentException("Invalid plugin id");
        ObjectNode trusted = object(optionalObject(settings, "plugins").path(name), "Plugin is not approved: " + name);
        String version = requiredText(trusted, "version");
        String relative = "managed-plugins/" + name + ".jar";
        byte[] jar = files.get(relative);
        if (jar == null) {
            Path file = trustedFile(requiredText(trusted, "jar"));
            if (Files.size(file) > 48 * 1024 * 1024) throw new IllegalArgumentException("Plugin is too large: " + name);
            jar = Files.readAllBytes(file);
            files.put(relative, jar);
        }
        String actual = ScenarioStore.digest(jar);
        String pinned = text(trusted, "sha256", actual);
        if (!pinned.equalsIgnoreCase(actual)) throw new IllegalArgumentException("Checksum differs for plugin " + name);
        return JSON.objectNode().put("id", name).put("version", version).put("jar", relative).put("sha256", actual);
    }

    private Path trustedFile(String specification) {
        if (specification == null || specification.isBlank()) throw new IllegalArgumentException("Trusted file path is empty");
        return settingsPath.getParent().resolve(specification).normalize();
    }

    private static ObjectNode firstDocument(Path root, String... names) throws IOException {
        for (String name : names) if (Files.isRegularFile(root.resolve(name))) return Documents.readYaml(root.resolve(name));
        return JSON.objectNode();
    }

    private static void scan(Path root, Path path, Map<Path, ObjectNode> scenarios,
                             Map<String, Path> queues, Set<Path> stack) throws IOException {
        if (stack.size() >= 25 || !stack.add(path)) throw new IllegalArgumentException("Circular or too deep subflow: " + root.relativize(path));
        if (scenarios.containsKey(path)) {
            stack.remove(path);
            return;
        }
        if (scenarios.size() >= 24) throw new IllegalArgumentException("Too many worker task queues in one release");
        ObjectNode scenario = Documents.readYaml(path);
        var pipeline = object(scenario.path("pipeline"), "pipeline");
        requiredText(pipeline, "name");
        array(pipeline.path("steps"), "pipeline.steps");
        scenarios.put(path, scenario);

        for (var child : optionalObject(scenario, "workflows").properties()) {
            String relative = requiredText(child.getValue(), "scenario");
            Path raw = Path.of(relative);
            if (raw.isAbsolute() || !path.getParent().resolve(raw).normalize().startsWith(root)) {
                throw new IllegalArgumentException("Subflow path must stay inside the bundle: " + relative);
            }
            Path referenced = Documents.releaseFile(root, root.relativize(path.getParent().resolve(raw).normalize()).toString());
            String key = requiredText(child.getValue(), "task-queue");
            Path existing = queues.putIfAbsent(key, referenced);
            if (existing != null && !existing.equals(referenced)) throw new IllegalArgumentException("Task queue refers to different subflows: " + key);
            scan(root, referenced, scenarios, queues, stack);
        }
        stack.remove(path);
    }
}
