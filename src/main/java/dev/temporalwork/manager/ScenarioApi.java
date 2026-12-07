package dev.temporalwork.manager;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import java.util.UUID;

final class ScenarioApi {
    private ScenarioApi() {}

    @Schema(description = "Provide either yaml or bundle_base64")
    record CreateScenario(
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, example = "Policy lifecycle") String name,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, example = "scenario.yaml") String entry,
            @Schema(example = "pipeline:\n  name: ExampleWorkflow\n  steps: []") String yaml,
            @JsonProperty("bundle_base64") @Schema(format = "byte", description = "Base64-encoded source ZIP") String bundleBase64) {}

    @Schema(description = "Provide either yaml or bundle_base64")
    record CreateVersion(
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, example = "scenario.yaml") String entry,
            @Schema(example = "pipeline:\n  name: ExampleWorkflow\n  steps: []") String yaml,
            @JsonProperty("bundle_base64") @Schema(format = "byte", description = "Base64-encoded source ZIP") String bundleBase64) {}

    record RenameScenario(@Schema(requiredMode = Schema.RequiredMode.REQUIRED, example = "Policy lifecycle") String name) {}

    record SetConnection(
            @Schema(allowableValues = {"http", "grpc", "kafka", "nats", "mail"}) String type,
            @Schema(description = "Worker connection settings for the selected type") ObjectNode settings,
            @JsonProperty("base_url") @Schema(description = "Short form for an HTTP connection", example = "http://localhost:8090") String baseUrl) {
        @JsonAnySetter
        void rejectUnknown(String name, Object value) {
            throw new IllegalArgumentException("Unknown connection property: " + name);
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Scenario(UUID id, String name, String createdAt, String archivedAt, int latestVersion) {}

    enum VersionState { DRAFT, INVALID, VALIDATED }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Version(UUID scenarioId, int version, String entry, String sha256, VersionState state, String validationError,
                   String createdAt, String validatedAt, UUID deploymentId, String releaseSha256) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Artifact(String entry, String taskQueue, String sha256) {}

    enum DeploymentState { QUEUED, STARTING, READY, FAILED, STOPPED }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Deployment(UUID id, UUID scenarioId, int version, DeploymentState state, String desiredState,
                      String error, String updatedAt,
                      @JsonInclude(JsonInclude.Include.NON_NULL) List<Worker> workers) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Worker(String taskQueue, String sha256, String healthUrl) {}

    record Observation(DeploymentState state, List<Worker> workers, String error) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Connection(String name, String type, boolean overridden,
                      @JsonInclude(JsonInclude.Include.NON_NULL) String baseUrl,
                      ObjectNode settings, List<ServiceMethod> methods) {}

    record OpenApiSource(@Schema(description = "OpenAPI 3.0/3.1 document as YAML or JSON") String source) {}

    record OpenApiOperation(String name, String method, String url,
                            @JsonProperty("request_types") List<String> requestTypes,
                            @JsonProperty("response_codes") List<String> responseCodes) {}
    record OpenApiPreview(String title, String server, List<OpenApiOperation> operations) {}

    record OpenApiImport(@Schema(description = "Original OpenAPI document") String source,
                         @Schema(description = "Selected operation aliases from the preview") List<String> methods,
                         @JsonProperty("base_url") @Schema(description = "Base URL when creating an HTTP service") String baseUrl,
                         @JsonProperty("replace_existing") boolean replaceExisting) {}

    record ServiceMethod(String name, ObjectNode settings) {}

    record ConnectionList(boolean writable, List<Connection> connections,
                          @JsonProperty("settings_token_required") boolean settingsTokenRequired) {}
    record Health(String status) {}
    record Error(String error) {}
}
