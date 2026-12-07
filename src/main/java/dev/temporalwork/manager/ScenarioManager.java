package dev.temporalwork.manager;


import com.fasterxml.jackson.databind.node.ObjectNode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.temporalwork.manager.ScenarioApi.*;

@RestController
final class ScenarioManager {
    private static final Logger LOG = LoggerFactory.getLogger(ScenarioManager.class);
    private final ScenarioStore store;
    private final ReleaseBuilder builder;
    private final WorkerExecutable worker;
    private final ScenarioSettings settings;
    private final String token;
    private final String connectionsToken;

    ScenarioManager(ScenarioStore store, ReleaseBuilder builder, ScenarioSettings settings, WorkerExecutable worker) {
        this.store = store;
        this.builder = builder;
        this.worker = worker;
        this.settings = settings;
        this.token = settings.apiToken();
        this.connectionsToken = settings.connectionsToken();
    }

    @ModelAttribute
    void authorize(HttpServletRequest request, jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        if (request.getRequestURI().startsWith(request.getContextPath() + "/api/")
                && !token.isBlank() && !same(request.getHeader("Authorization"), "Bearer " + token)) {
            throw new ManagerError(401, "Invalid scenario API token");
        }
    }

    @Operation(summary = "Check process liveness", tags = "Health")
    @GetMapping("/health/live")
    Health live() { return new Health("UP"); }

    @Operation(summary = "Check PostgreSQL readiness", tags = "Health")
    @ApiResponse(responseCode = "200", description = "Database is ready")
    @ApiResponse(responseCode = "503", description = "Database is unavailable")
    @GetMapping("/health/ready")
    ResponseEntity<Health> ready() {
        boolean ok = store.ready();
        return ResponseEntity.status(ok ? 200 : 503).body(new Health(ok ? "UP" : "DOWN"));
    }

    @Operation(summary = "List active scenarios", tags = "Scenarios")
    @GetMapping("/api/v1/scenarios")
    List<Scenario> list() throws SQLException {
        return store.scenarios().stream().map(row -> view(row, Scenario.class)).toList();
    }

    @Operation(summary = "Create a scenario and its first version", tags = "Scenarios",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = CreateScenario.class),
                    examples = @ExampleObject(name = "YAML scenario", value = """
                            {"name":"Policy lifecycle","entry":"scenario.yaml",
                             "yaml":"pipeline: {name: ExampleWorkflow, steps: []}"}
                            """))))
    @PostMapping(value = "/api/v1/scenarios", consumes = "application/json")
    @ResponseStatus(HttpStatus.CREATED)
    Scenario create(@RequestBody CreateScenario request) throws Exception {
        return view(store.create(name(request.name()), source(request.entry(), request.yaml(), request.bundleBase64())),
                Scenario.class);
    }

    @Operation(summary = "Get a scenario", tags = "Scenarios")
    @GetMapping("/api/v1/scenarios/{id}")
    Scenario get(@PathVariable("id") UUID id) throws SQLException { return view(store.scenario(id), Scenario.class); }

    @Operation(summary = "Rename a scenario", tags = "Scenarios")
    @PatchMapping(value = "/api/v1/scenarios/{id}", consumes = "application/json")
    Scenario rename(@PathVariable("id") UUID id, @RequestBody RenameScenario request) throws SQLException {
        return view(store.rename(id, name(request.name())), Scenario.class);
    }

    @Operation(summary = "Archive a scenario", tags = "Scenarios")
    @DeleteMapping("/api/v1/scenarios/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void archive(@PathVariable("id") UUID id) throws SQLException { store.archive(id); }

    @Operation(summary = "List saved versions", tags = "Versions")
    @GetMapping("/api/v1/scenarios/{id}/versions")
    List<Version> versions(@PathVariable("id") UUID id) throws SQLException {
        return store.versions(id).stream().map(row -> view(row, Version.class)).toList();
    }

    @Operation(summary = "Save a new version", tags = "Versions",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = CreateVersion.class),
                    examples = @ExampleObject(name = "YAML version", value = """
                            {"entry":"scenario.yaml","yaml":"pipeline: {name: ExampleWorkflow, steps: []}"}
                            """))))
    @PostMapping(value = "/api/v1/scenarios/{id}/versions", consumes = "application/json")
    @ResponseStatus(HttpStatus.CREATED)
    Version addVersion(@PathVariable("id") UUID id, @RequestBody CreateVersion request) throws Exception {
        return view(store.addVersion(id, source(request.entry(), request.yaml(), request.bundleBase64())), Version.class);
    }

    @Operation(summary = "Get a version and its validation state", tags = "Versions")
    @GetMapping("/api/v1/scenarios/{id}/versions/{v}")
    Version version(@PathVariable("id") UUID id, @PathVariable("v") int number) throws SQLException {
        return view(store.version(id, positive(number)), Version.class);
    }

    @Operation(summary = "Read scenario and activity configuration as JSON by file path", tags = "Versions")
    @GetMapping("/api/v1/scenarios/{id}/versions/{v}/documents")
    ObjectNode documents(@PathVariable("id") UUID id, @PathVariable("v") int number) throws SQLException {
        return store.documents(id, positive(number));
    }

    @Operation(summary = "Create a version with JSON document replacements", tags = "Versions")
    @PostMapping(value = "/api/v1/scenarios/{id}/versions/{v}/documents", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    Version editDocuments(@PathVariable("id") UUID id, @PathVariable("v") int number,
                          @RequestBody ObjectNode changes) throws IOException, SQLException {
        var base = store.revision(id, positive(number), false);
        return view(store.addVersion(id, ScenarioDocuments.replace(base, changes)), Version.class);
    }

    @Operation(summary = "Download the saved source ZIP", tags = "Versions")
    @ApiResponse(responseCode = "200", description = "Source bundle",
            content = @Content(mediaType = "application/zip", schema = @Schema(type = "string", format = "binary")))
    @GetMapping(value="/api/v1/scenarios/{id}/versions/{v}/bundle", produces="application/zip")
    ResponseEntity<byte[]> bundle(@PathVariable("id") UUID id, @PathVariable("v") int number) throws SQLException {
        return ResponseEntity.ok().header("Content-Disposition", "attachment; filename=scenario-v" + number + ".zip")
                .body(store.revision(id,positive(number),false).source());
    }

    @Operation(summary = "Download one validated standalone worker package", tags = "Versions")
    @ApiResponse(responseCode = "409", description = "Validate this version before downloading the worker package")
    @GetMapping(value = {
            "/api/v1/scenarios/{id}/versions/{v}/worker-package",
            "/api/v1/scenarios/{id}/versions/{v}/release"
    }, produces = "application/zip")
    ResponseEntity<byte[]> workerPackage(@PathVariable("id") UUID id, @PathVariable("v") int number,
            @RequestParam(name = "entry", required = false) String entry) throws SQLException {
        var artifact = store.artifact(id, positive(number), entry == null ? null : ScenarioBundle.entry(entry));
        String filename = java.nio.file.Path.of(artifact.entry()).getFileName().toString()
                .replaceFirst("(?i)\\.ya?ml$", "").replaceAll("[^A-Za-z0-9._-]", "_");
        return ResponseEntity.ok().header("Content-Disposition",
                        "attachment; filename=" + filename + "-worker-v" + number + ".zip")
                .eTag("\"" + artifact.sha256() + "\"")
                .header("X-Release-SHA256", artifact.sha256())
                .contentLength(artifact.bytes().length).body(artifact.bytes());
    }

    @Operation(summary = "List the standalone worker packages of a validated version", tags = "Versions")
    @GetMapping("/api/v1/scenarios/{id}/versions/{v}/worker-packages")
    List<Artifact> workerPackages(@PathVariable("id") UUID id, @PathVariable("v") int number) throws SQLException {
        return store.artifacts(id, positive(number));
    }

    @Operation(summary = "Validate this version before publication", tags = "Versions")
    @ApiResponse(responseCode = "200", description = "Version validated",
            content = @Content(schema = @Schema(implementation = Version.class)))
    @ApiResponse(responseCode = "422", description = "Version invalid. See validation_error",
            content = @Content(schema = @Schema(implementation = Version.class)))
    @PostMapping("/api/v1/scenarios/{id}/versions/{v}/validate")
    ResponseEntity<Version> check(@PathVariable("id") UUID id, @PathVariable("v") int number) throws SQLException {
        var result = view(validate(id, positive(number)), Version.class);
        return ResponseEntity.status(result.state() == VersionState.VALIDATED ? 200 : 422).body(result);
    }

    @Operation(summary = "Publish a validated version", tags = "Deployments")
    @ApiResponse(responseCode = "202", description = "Deployment accepted",
            content = @Content(schema = @Schema(implementation = Deployment.class)))
    @ApiResponse(responseCode = "409", description = "Version must be validated first",
            content = @Content(schema = @Schema(implementation = ScenarioApi.Error.class)))
    @PostMapping("/api/v1/scenarios/{id}/versions/{v}/publish")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Deployment publish(@PathVariable("id") UUID id, @PathVariable("v") int number) throws SQLException {
        return view(store.publish(id,positive(number)), Deployment.class);
    }

    @Operation(summary = "Get deployment state and worker endpoints", tags = "Deployments")
    @GetMapping("/api/v1/deployments/{id}")
    Deployment deployment(@PathVariable("id") UUID id) throws SQLException {
        return view(store.deployment(id), Deployment.class);
    }

    @Operation(summary = "Report worker state observed by the deployment runner", tags = "Deployments")
    @PostMapping("/api/v1/deployments/{id}/observe")
    Deployment observe(@PathVariable("id") UUID id, @RequestBody Observation report) throws SQLException {
        return view(store.observe(id, report), Deployment.class);
    }

    @Operation(summary = "Request worker shutdown", tags = "Deployments")
    @PostMapping("/api/v1/deployments/{id}/stop")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Deployment stop(@PathVariable("id") UUID id) throws SQLException {
        return view(store.stop(id), Deployment.class);
    }

    @Operation(summary = "List configured service connections", tags = "Connections")
    @GetMapping("/api/v1/activity-contracts")
    ObjectNode activityContracts() {
        return OperationContracts.catalog();
    }

    @GetMapping("/api/v1/connections")
    synchronized ConnectionList connections() throws SQLException {
        boolean protectedEdits = !connectionsToken.isBlank();
        var listing = builder.connections().listing(store.connectionOverrides(), store.serviceMethods(), token.isBlank() || protectedEdits);
        listing.put("settings_token_required", protectedEdits);
        return view(listing, ConnectionList.class);
    }

    @Operation(summary = "Create or update a service connection", tags = "Connections")
    @PutMapping(value = "/api/v1/connections/{name}", consumes = "application/json")
    synchronized ConnectionList saveConnection(@PathVariable("name") String name, @RequestBody SetConnection request,
                                  HttpServletRequest servlet) throws SQLException {
        authorizeConnection(servlet);
        var directory = builder.connections();
        var overrides = store.connectionOverrides();
        store.saveConnection(name, directory.validateConnection(name, request, overrides));
        return connections();
    }

    @Operation(summary = "Remove a service connection override", tags = "Connections")
    @DeleteMapping("/api/v1/connections/{name}")
    synchronized ConnectionList deleteConnection(@PathVariable("name") String name, HttpServletRequest request) throws SQLException {
        authorizeConnection(request);
        ConnectionDirectory.validateAlias(name);
        if (!builder.connections().hasDefault(name) && !store.serviceMethods().path(name).isEmpty()) {
            throw new ManagerError(409, "Remove the service methods before deleting the service");
        }
        store.removeConnection(name);
        return connections();
    }

    @Operation(summary = "Create or update a service method", tags = "Connections")
    @PutMapping(value = "/api/v1/connections/{name}/methods/{method}", consumes = "application/json")
    synchronized ConnectionList saveServiceMethod(@PathVariable("name") String name, @PathVariable("method") String method,
                                                   @RequestBody ObjectNode settings, HttpServletRequest servlet) throws SQLException {
        authorizeConnection(servlet);
        ConnectionDirectory.validateAlias(name);
        ConnectionDirectory.validateAlias(method);
        builder.connections().validateMethod(name, settings, store.connectionOverrides());
        store.saveServiceMethod(name, method, settings);
        return connections();
    }

    @Operation(summary = "Preview an OpenAPI document without writing to the catalog", tags = "Connections")
    @PostMapping(value = "/api/v1/connections/openapi/preview", consumes = "application/json")
    OpenApiPreview previewOpenApi(@RequestBody OpenApiSource request) {
        return OpenApiCatalog.parse(request.source()).preview();
    }

    @Operation(summary = "Import selected OpenAPI operations and contracts in one database transaction", tags = "Connections")
    @PostMapping(value = "/api/v1/connections/{name}/openapi", consumes = "application/json")
    synchronized ConnectionList importOpenApi(@PathVariable("name") String name, @RequestBody OpenApiImport request,
                                              HttpServletRequest servlet) throws SQLException {
        authorizeConnection(servlet);
        ConnectionDirectory.validateAlias(name);
        if (request.methods() == null || request.methods().isEmpty() || request.methods().size() > 1000) {
            throw new IllegalArgumentException("Select between one and 1000 OpenAPI methods");
        }
        var plan = OpenApiCatalog.parse(request.source());
        var directory = builder.connections();
        var overrides = store.connectionOverrides();
        var existing = directory.snapshot(overrides).get(name);
        ObjectNode newService = null;
        if (existing == null) {
            String address = request.baseUrl() == null || request.baseUrl().isBlank() ? plan.preview().server() : request.baseUrl();
            newService = directory.validateConnection(name, new SetConnection(null, null, address), overrides);
            overrides.set(name, newService);
        } else if (!existing.has("base-url")) {
            throw new ManagerError(409, "OpenAPI can only be imported into an HTTP service");
        }
        var selected = new LinkedHashMap<String, ObjectNode>();
        for (String method : new LinkedHashSet<>(request.methods())) {
            if (method == null) throw new IllegalArgumentException("An OpenAPI method alias cannot be null");
            var definition = plan.methods().get(method);
            if (definition == null) throw new IllegalArgumentException("Unknown OpenAPI method: " + method);
            directory.validateMethod(name, definition, overrides);
            selected.put(method, definition);
        }
        store.importServiceMethods(name, newService, selected, request.replaceExisting());
        return connections();
    }

    @Operation(summary = "Remove a service method", tags = "Connections")
    @DeleteMapping("/api/v1/connections/{name}/methods/{method}")
    synchronized ConnectionList deleteServiceMethod(@PathVariable("name") String name, @PathVariable("method") String method,
                                                     HttpServletRequest servlet) throws SQLException {
        authorizeConnection(servlet);
        ConnectionDirectory.validateAlias(name);
        ConnectionDirectory.validateAlias(method);
        store.removeServiceMethod(name, method);
        return connections();
    }

    private static <T> T view(ObjectNode row, Class<T> type) {
        return Documents.JSON.convertValue(row, type);
    }

    private void authorizeConnection(HttpServletRequest request) {
        if (connectionsToken.isBlank() && token.isBlank()) return;
        if (connectionsToken.isBlank() || !same(request.getHeader("X-Connections-Token"), connectionsToken))
            throw new ManagerError(403,"Connection editing requires the settings token");
    }

    @ExceptionHandler(ManagerError.class)
    ResponseEntity<Map<String,String>> managerError(ManagerError error) { return failure(error.status, error.getMessage()); }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String,String>> invalid(IllegalArgumentException error) { return failure(400,error.getMessage()); }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Map<String,String>> malformedJson() { return failure(400, "Expected a valid JSON request"); }

    @ExceptionHandler(SQLException.class)
    ResponseEntity<Map<String,String>> database(SQLException error) {
        LOG.error("Database request failed", error);
        return failure(503, "Scenario database unavailable");
    }

    private static ResponseEntity<Map<String,String>> failure(int status, String message) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(Map.of("error",message == null ? "Request failed" : message));
    }

    private static boolean same(String actual, String expected) {
        return actual != null && MessageDigest.isEqual(actual.getBytes(StandardCharsets.UTF_8),expected.getBytes(StandardCharsets.UTF_8));
    }

    private static int positive(int number) {
        if (number < 1) throw new IllegalArgumentException("Version must be positive");
        return number;
    }

    private ObjectNode validate(UUID id, int number) throws SQLException {
        var revision = store.revision(id,number,false);
        if ("VALIDATED".equals(revision.state())) return store.version(id, number);
        worker.requireAvailable();
        var overrides = builder.connections().snapshot(store.connectionOverrides());
        Map<String, byte[]> prepared;
        try {
            prepared = WorkerPackage.buildAll(id, number, revision, overrides, builder, catalogPins());
            worker.validatePackages(prepared);
        } catch (ManagerError error) {
            if (error.status != 422) throw error;
            return store.recordValidation(id, number, Map.of(), error.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ManagerError(503, "Worker package validation was interrupted");
        } catch (Exception | LinkageError | java.util.ServiceConfigurationError failure) {
            String message = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
            LOG.warn("Scenario {} version {} validation failed: {}", id, number, message);
            return store.recordValidation(id,number,Map.of(),message.substring(0,Math.min(3500,message.length())));
        }
        return store.recordValidation(id,number,prepared,null);
    }

    private ObjectNode catalogPins() throws IOException {
        if (settings.activityCatalogLock().isBlank()) return Documents.JSON.createObjectNode();
        var lock = Documents.readYaml(java.nio.file.Path.of(settings.activityCatalogLock()));
        if (!"temporal-activity-catalog-1".equals(lock.path("format").asText())) {
            throw new ManagerError(503, "Unsupported activity catalog lock format");
        }
        return JsonValues.object(lock.path("plugins"), "catalog lock plugins");
    }

    private static ScenarioStore.Source source(String filename, String yaml, String bundleBase64) throws IOException {
        String entry = ScenarioBundle.entry(required(filename, "entry"));
        if ((yaml == null) == (bundleBase64 == null)) {
            throw new IllegalArgumentException("Supply either yaml or bundle_base64");
        }
        byte[] bundle;
        if (yaml != null) {
            byte[] bytes = required(yaml, "yaml").getBytes(StandardCharsets.UTF_8);
            if (bytes.length > ScenarioBundle.SOURCE_LIMIT) throw new ManagerError(413,"YAML is too large");
            bundle = ScenarioBundle.zip(Map.of(entry,bytes));
        } else bundle = Base64.getDecoder().decode(required(bundleBase64, "bundle_base64"));
        try {
            if (!ScenarioBundle.read(bundle,false).containsKey(entry)) throw new IllegalArgumentException("Entry is missing from the ZIP");
        } catch (IOException failure) {
            throw new IllegalArgumentException("Invalid ZIP bundle", failure);
        }
        return new ScenarioStore.Source(entry,bundle);
    }

    private static String name(String name) {
        String value = required(name, "name").strip();
        if (value.length() > 160 || value.isEmpty()) throw new IllegalArgumentException("Name must contain 1 to 160 characters");
        return value;
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must be a non-empty string");
        return value;
    }
}
