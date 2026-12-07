package dev.temporalwork.manager;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import static dev.temporalwork.manager.JsonValues.JSON;
import static org.junit.jupiter.api.Assertions.*;

class WorkerPackageTest {
    @Test
    void exportsOnlyOneScenarioAndItsDependenciesWithMatchingChildQueue() throws Exception {
        var source = ScenarioBundle.zip(Map.of(
                "parent.yaml", bytes("""
                        workflows:
                          child: {scenario: flows/child.yaml, task-queue: old}
                        pipeline:
                          name: Parent
                          steps:
                            - {activity: Read}
                            - {type: subflow, workflow: child}
                        """),
                "flows/child.yaml", bytes("pipeline: {name: Child, steps: [{activity: Transform}]}"),
                "catalog.yaml", bytes("""
                        Read@1: {plugin: activity-http, kind: http, connection: api, response-schema: Body}
                        Transform@1: {plugin: activity-remap, kind: remap, transform-file: main.jslt}
                        Unused@1: {plugin: unused, kind: unused, connection: ignored}
                        """),
                "schemas.yaml", bytes("Body: {type: object}\nInput: {type: object}\nOther: {type: integer}"),
                "main.jslt", bytes("import \"part.jslt\" as part\n."),
                "part.jslt", bytes("."),
                "unused.jslt", bytes(".")));
        var revision = new ScenarioStore.Revision("parent.yaml", "DRAFT", source, null);
        var overrides = JSON.objectNode();
        overrides.putObject("api").put("base-url", "http://localhost:8090");
        overrides.putObject("ignored").put("base-url", "http://localhost:8091");
        UUID id = UUID.randomUUID();

        var parent = ScenarioBundle.read(WorkerPackage.build(id, 3, revision, null, overrides, "Input"), true);
        var child = ScenarioBundle.read(WorkerPackage.build(id, 3, revision, "flows/child.yaml", overrides, null), true);
        var parentMetadata = Documents.JSON.readTree(parent.get(WorkerPackage.MANIFEST));
        var childMetadata = Documents.JSON.readTree(child.get(WorkerPackage.MANIFEST));

        assertEquals(childMetadata.path("task-queue"), parentMetadata.at("/child-queues/child"));
        assertTrue(parent.containsKey("parent.yaml"));
        assertFalse(parent.containsKey("flows/child.yaml"));
        assertFalse(child.containsKey("parent.yaml"));
        assertFalse(parent.containsKey("main.jslt"));
        assertTrue(child.containsKey("main.jslt"));
        assertTrue(child.containsKey("part.jslt"));
        assertFalse(child.containsKey("unused.jslt"));
        assertEquals(1, Documents.JSON.readTree(parent.get("java-catalog.yaml")).size());
        assertEquals(2, Documents.JSON.readTree(parent.get("java-schemas.yaml")).size());
        assertEquals(1, parentMetadata.path("connections").size());
    }

    @Test
    void rejectsWrongPathBindingsAndMissingMailConnectionBeforeExport() throws Exception {
        var id = UUID.randomUUID();
        var overrides = JSON.objectNode();
        var wrongPath = assertThrows(ManagerError.class, () -> WorkerPackage.build(id, 1, printRevision(
                "path-params: {policy_id: ctx.policy_id}", ""), null, overrides, null));
        assertEquals(422, wrongPath.status);
        assertTrue(wrongPath.getMessage().contains("Read@1: path-params.id"), wrongPath.getMessage());

        var noMail = assertThrows(ManagerError.class, () -> WorkerPackage.build(id, 2, printRevision(
                "path-params: {id: ctx.policy_id}", ""), null, overrides, null));
        assertEquals(422, noMail.status);
        assertTrue(noMail.getMessage().contains("Send@1: select a mail connection"), noMail.getMessage());

        var fixed = ScenarioBundle.read(WorkerPackage.build(id, 3, printRevision(
                "path-params: {id: ctx.policy_id}", "connection: mail"), null, overrides, null), true);
        var catalog = Documents.JSON.readTree(fixed.get("java-catalog.yaml"));
        assertEquals("ctx.policy_id", catalog.at("/Read@1/path-params/id").asText());
        assertEquals("mail", catalog.at("/Send@1/connection").asText());
    }

    @Test
    void freezesPluginPinsSchemasAndCredentialReferencesForTheStandalonePackage() throws Exception {
        var pins = JSON.objectNode();
        pins.putObject("activity-mail").put("version", "0.1.0").put("sha256", "a".repeat(64));
        var profile = new ReleaseBuilder(null, new WorkerExecutable(null));
        UUID id = UUID.randomUUID();
        var scenario = "pipeline: {name: Print, steps: [{activity: Send}]}";
        var config = """
                Send@1:
                  plugin: activity-mail
                  kind: mail
                  transport: {delivery: smtp, host: localhost}
                  account: billing
                  message: {subject: Printed, text: Ready}
                """;
        var source = ScenarioBundle.zip(Map.of("print.yaml", bytes(scenario), "catalog.yaml", bytes(config)));
        var revision = new ScenarioStore.Revision("print.yaml", "DRAFT", source, null);
        var packages = WorkerPackage.buildAll(id, 1, revision, JSON.objectNode(), profile, pins);
        var files = ScenarioBundle.read(packages.get("print.yaml"), true);
        var manifest = Documents.JSON.readTree(files.get(WorkerPackage.MANIFEST));
        assertEquals("temporal-work-scenario-2", manifest.path("format").asText());
        assertEquals("a".repeat(64), manifest.at("/plugins/activity-mail/sha256").asText());
        assertEquals(1, manifest.path("activity-contract-version").asInt());
        assertTrue(manifest.at("/configuration-schemas/Send@1/properties/account").isObject());
        assertEquals("billing", Documents.JSON.readTree(files.get("java-catalog.yaml")).at("/Send@1/account").asText());

        var unsecured = ScenarioBundle.zip(Map.of("print.yaml", bytes(scenario), "catalog.yaml",
                bytes(config.replace("host: localhost", "host: localhost, username: example, password: demo"))));
        var legacy = new ScenarioStore.Revision("print.yaml", "DRAFT", unsecured, null);
        var failure = assertThrows(IllegalArgumentException.class,
                () -> WorkerPackage.buildAll(id, 1, legacy, JSON.objectNode(), profile, pins));
        assertTrue(failure.getMessage().contains("transport.password"));
        assertFalse(failure.getMessage().contains("demo"));
    }

    private static ScenarioStore.Revision printRevision(String pathParams, String mailConnection) throws Exception {
        var bundle = ScenarioBundle.zip(Map.of(
                "print.yaml", bytes("pipeline: {name: Print, steps: [{activity: Read}, {activity: Send}]}"),
                "catalog.yaml", bytes("""
                        Read@1:
                          plugin: activity-http
                          kind: http
                          url: /api/projections/{id}
                          %s
                        Send@1:
                          plugin: activity-mail
                          kind: mail
                          %s
                        """.formatted(pathParams, mailConnection))));
        return new ScenarioStore.Revision("print.yaml", "DRAFT", bundle, null);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
