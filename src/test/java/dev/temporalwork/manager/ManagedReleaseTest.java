package dev.temporalwork.manager;


import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static dev.temporalwork.manager.JsonValues.JSON;
import static org.junit.jupiter.api.Assertions.*;

final class ManagedReleaseTest {
    @TempDir Path work;

    @Test
    @EnabledIfSystemProperty(named = "scenario.worker.jar", matches = ".+")
    @EnabledIfSystemProperty(named = "scenario.remap.jar", matches = ".+")
    void runsWorkerValidationBeforeReturningBundle() throws Exception {
        var builder = builder();
        var id = UUID.randomUUID();
        var missing = assertThrows(IllegalArgumentException.class, () -> builder.build(id, 1, input(false, true), JSON.objectNode()));
        assertTrue(missing.getMessage().contains("source-schema"), missing.getMessage());

        var missingTarget = assertThrows(IllegalArgumentException.class,
                () -> builder.build(id, 1, input(true, false), JSON.objectNode()));
        assertTrue(missingTarget.getMessage().contains("target-schema"), missingTarget.getMessage());

        byte[] release = builder.build(id, 1, input(true, true), JSON.objectNode());
        Path bundle = Files.createDirectory(work.resolve("compiled"));
        ScenarioBundle.write(bundle, ScenarioBundle.read(release, true));
        var manifest = Documents.readYaml(bundle.resolve("managed-worker-1.yaml"));
        assertEquals("scenario-" + id + "-v1-1", manifest.path("task-queue").asText());
    }

    @Test
    @EnabledIfSystemProperty(named = "scenario.worker.jar", matches = ".+")
    @EnabledIfSystemProperty(named = "scenario.remap.jar", matches = ".+")
    void releaseContainsTheEntryAndChildManifestsForManualStart() throws Exception {
        var source = ScenarioBundle.read(input(true, true).source(), false);
        source.put("parent.yaml", encode("""
                workflows:
                  SchemaGate: {scenario: ./scenario.yaml, task-queue: gate}
                pipeline:
                  name: Parent
                  steps:
                    - {name: run_child, type: subflow, workflow: SchemaGate}
                """));
        var revision = new ScenarioStore.Revision("parent.yaml", "DRAFT", ScenarioBundle.zip(source), null);
        var release = ScenarioBundle.read(builder().build(UUID.randomUUID(), 2, revision, JSON.objectNode()), true);
        var manifests = Documents.JSON.readTree(release.get(ScenarioBundle.INDEX));
        var parent = Documents.JSON.readTree(release.get("managed-worker-1.yaml"));
        var child = Documents.JSON.readTree(release.get("managed-worker-2.yaml"));

        assertEquals(2, manifests.size());
        assertEquals("managed-worker-1.yaml", manifests.get(0).asText());
        assertEquals("parent.yaml", parent.path("scenario").asText());
        assertEquals("scenario.yaml", child.path("scenario").asText());
        assertEquals(child.path("task-queue"), parent.at("/queue-overrides/gate"));
        assertTrue(release.containsKey(child.at("/plugins/0/jar").asText()));
        assertTrue(release.containsKey("map.jslt"));
        var guide = new String(release.get(ScenarioBundle.WORKER_README), StandardCharsets.UTF_8);
        assertTrue(guide.contains("worker managed-worker-1.yaml"));
        assertTrue(guide.contains("worker managed-worker-2.yaml"));
        assertTrue(guide.contains("start managed-worker-1.yaml"));
    }

    @Test
    @EnabledIfSystemProperty(named = "scenario.worker.jar", matches = ".+")
    void childYamlMustRemainInBundle() throws Exception {
        Path scratch = Files.createTempFile(work, "outside-", ".yaml");
        Files.writeString(scratch, "pipeline: {name: Outside, steps: []}\n");
        byte[] yaml = encode("""
                workflows:
                  Other:
                    scenario: %s
                    task-queue: other
                pipeline:
                  name: Parent
                  steps:
                    - {name: run_child, type: subflow, workflow: Other}
                """.formatted(scratch));
        var exception = assertThrows(IllegalArgumentException.class,
                () -> new ReleaseBuilder(null, new WorkerExecutable(workerTestJar())).build(UUID.randomUUID(), 1,
                        new ScenarioStore.Revision("parent.yaml", "DRAFT", ScenarioBundle.zip(Map.of("parent.yaml", yaml)), null),
                        JSON.objectNode()));
        assertTrue(exception.getMessage().contains("inside the bundle"));
    }

    @Test
    void connectionSnapshotKeepsHeadersOutsideOfDirectoryListing() throws Exception {
        var directory = new ConnectionDirectory(Documents.JSON.readValue("""
                {"profiles":{"base-url":"http://localhost:1","headers":{"X-Test":"test-only"}},
                 "mail":{"delivery":"file"}}
                """, com.fasterxml.jackson.databind.node.ObjectNode.class));
        String endpoint = "http://localhost:2";
        var override = directory.validateConnection("profiles", new ScenarioApi.SetConnection(null, null, endpoint), JSON.objectNode());
        var overrides = JSON.objectNode();
        overrides.set("profiles", override);
        var snapshot = directory.snapshot(overrides);
        overrides.putObject("profiles").put("base-url", "http://localhost:3");
        assertFalse(directory.listing(overrides, JSON.objectNode(), true).toString().contains("test-only"));
        assertEquals("test-only", snapshot.at("/profiles/headers/X-Test").asText());
        assertEquals(endpoint, snapshot.at("/profiles/base-url").asText());
        assertThrows(IllegalArgumentException.class, () -> directory.validateConnection("profiles", new ScenarioApi.SetConnection(null, null, "http://user:password@localhost"), overrides));
        assertThrows(IllegalArgumentException.class, () -> directory.validateConnection("mail", new ScenarioApi.SetConnection(null, null, endpoint), overrides));
    }

    @Test
    void serviceMethodsAcceptOnlyTransportSpecificFields() {
        var directory = new ConnectionDirectory(JSON.objectNode());
        var http = directory.validateConnection("profiles", new ScenarioApi.SetConnection("http",
                JSON.objectNode().put("base-url", "http://localhost:8090"), null), JSON.objectNode());
        var kafka = directory.validateConnection("broker", new ScenarioApi.SetConnection("kafka",
                JSON.objectNode().put("bootstrap-servers", "localhost:9092"), null), JSON.objectNode());
        var overrides = JSON.objectNode();
        overrides.set("profiles", http);
        overrides.set("broker", kafka);
        var method = JSON.objectNode().put("method", "GET").put("url", "/api/parties/{partyId}");
        directory.validateMethod("profiles", method, overrides);
        directory.validateMethod("broker", JSON.objectNode().put("topic", "policy.created"), overrides);
        assertThrows(IllegalArgumentException.class, () -> directory.validateMethod("broker", method, overrides));
        assertThrows(IllegalArgumentException.class,
                () -> directory.validateMethod("profiles", method.deepCopy().put("data", "ctx.data"), overrides));

        var methods = JSON.objectNode();
        methods.putObject("profiles").set("get-party", method);
        assertTrue(directory.listing(overrides, methods, true).toString().contains("get-party"));
        assertFalse(directory.snapshot(overrides).toString().contains("get-party"));
    }

    @Test
    void acceptsMailConnectionEnvironmentReferencesAndTimeout() {
        var directory = new ConnectionDirectory(JSON.objectNode());
        var settings = JSON.objectNode().put("delivery", "smtp").put("host", "smtp.test")
                .put("from-env", "MAIL_FROM").put("to-env", "MAIL_TO").put("timeout-ms", 20_000);
        var overrides = JSON.objectNode();
        var saved = directory.validateConnection("smtp", new ScenarioApi.SetConnection("mail", settings, null), overrides);
        overrides.set("smtp", saved);
        assertTrue(directory.listing(overrides, JSON.objectNode(), true).toString().contains("MAIL_FROM"));
        assertThrows(IllegalArgumentException.class, () -> directory.validateConnection("smtp",
                new ScenarioApi.SetConnection("mail", settings.deepCopy().put("from", "test@example.invalid"), null),
                overrides));
    }

    @Test
    void exposesRabbitMqAndRedisAsDistinctCatalogTypes() {
        var directory = new ConnectionDirectory(JSON.objectNode());
        var overrides = JSON.objectNode();
        var rabbit = JSON.objectNode().put("host", "localhost").put("port", 5672).put("tls", false);
        var redis = JSON.objectNode().put("servers", "localhost:6379").put("timeout-ms", 2000);
        overrides.set("broker", directory.validateConnection("broker", new ScenarioApi.SetConnection("rabbitmq", rabbit, null),
                overrides));
        overrides.set("cache", directory.validateConnection("cache", new ScenarioApi.SetConnection("redis", redis, null),
                overrides));
        var entries = directory.listing(overrides, JSON.objectNode(), true).path("connections");
        assertEquals("rabbitmq", entries.get(0).path("type").asText());
        assertEquals("redis", entries.get(1).path("type").asText());
        assertEquals("standalone", entries.get(1).at("/settings/redis-mode").asText());
        var badCluster = redis.deepCopy().put("redis-mode", "cluster").put("database", 1);
        assertThrows(IllegalArgumentException.class, () -> directory.validateConnection("cache",
                new ScenarioApi.SetConnection("redis", badCluster, null), overrides));
    }

    private ReleaseBuilder builder() throws Exception {
        Path jar = Path.of(System.getProperty("scenario.remap.jar")).toRealPath();
        Path settings = work.resolve("settings.yaml");
        Files.writeString(settings, "plugins:\n  activity-remap:\n    version: 0.1.0\n    jar: " + jar + "\n");
        return new ReleaseBuilder(settings, new WorkerExecutable(workerTestJar()));
    }

    private static Path workerTestJar() { return Path.of(System.getProperty("scenario.worker.jar")); }

    private static ScenarioStore.Revision input(boolean includeSource, boolean includeTarget) throws Exception {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("scenario.yaml", encode("""
                pipeline:
                  name: SchemaGate
                  steps:
                    - {name: map, type: sequential, activity: Map}
                """));
        files.put("catalog.yaml", encode("""
                Map@1:
                  plugin: activity-remap
                  kind: remap
                  input: ctx.data
                  transform-file: map.jslt
                """ + (includeSource ? "  source-schema: Shape@1\n" : "")
                + (includeTarget ? "  target-schema: Mapped@1\n" : "")));
        files.put("schemas.yaml", encode("""
                Shape@1:
                  type: object
                  required: [amount]
                  properties:
                    amount: {type: integer}
                Mapped@1:
                  type: object
                  required: [mapped]
                  properties:
                    mapped: {type: integer, minimum: 2}
                """));
        files.put("map.jslt", encode("{\"mapped\": .amount + 1}"));
        return new ScenarioStore.Revision("scenario.yaml", "DRAFT", ScenarioBundle.zip(files), null);
    }

    private static byte[] encode(String value) { return value.getBytes(StandardCharsets.UTF_8); }
}
