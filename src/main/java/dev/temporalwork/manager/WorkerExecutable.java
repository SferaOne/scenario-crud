package dev.temporalwork.manager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

final class WorkerExecutable {
    private final Path jar;

    WorkerExecutable(Path jar) {
        this.jar = jar == null ? null : jar.toAbsolutePath().normalize();
    }

    void requireAvailable() {
        if (jar == null || !Files.isRegularFile(jar) || !Files.isReadable(jar)) {
            throw new ManagerError(503, "Set SCENARIO_WORKER_JAR to a readable worker JAR for package validation");
        }
    }

    ProcessBuilder command(String... arguments) {
        requireAvailable();
        var java = Path.of(System.getProperty("java.home"), "bin", "java");
        var command = new ArrayList<>(List.of(java.toString(), "-jar", jar.toString()));
        command.addAll(List.of(arguments));
        var process = new ProcessBuilder(command);
        process.environment().keySet().removeIf(key -> key.startsWith("SCENARIO_"));
        return process;
    }

    void validate(Path manifest) throws IOException, InterruptedException {
        invoke("validate", manifest);
    }

    void validatePackages(Map<String, byte[]> packages) throws IOException, InterruptedException {
        Path staging = Files.createTempDirectory("validate-worker-packages-");
        try {
            Path archive = staging.resolve("worker-package.zip");
            for (var entry : packages.entrySet()) {
                Files.write(archive, entry.getValue());
                try {
                    validate(archive);
                } catch (IllegalArgumentException failure) {
                    throw new IllegalArgumentException(entry.getKey() + ": " + failure.getMessage(), failure);
                }
            }
        } finally {
            ScenarioBundle.purge(staging);
        }
    }

    Set<String> activities(Path scenario) throws IOException, InterruptedException {
        Set<String> names = new LinkedHashSet<>();
        var result = JsonValues.array(Documents.JSON.readTree(invoke("activities",scenario)), "worker activity list");
        result.forEach(name -> names.add(name.asText()));
        return names;
    }

    private byte[] invoke(String action, Path input) throws IOException, InterruptedException {
        Path log = Files.createTempFile(input.getParent(), "worker-", ".log");
        try {
            Process check = command(action, input.toString(), "--log-level", "error")
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                if (!check.waitFor(30, TimeUnit.SECONDS)) throw new IOException("Worker " + action + " timed out");
                if (check.exitValue() != 0) {
                    try (var output = Files.newInputStream(log)) {
                        var detail = new String(output.readNBytes(4000), StandardCharsets.UTF_8).strip();
                        throw new IllegalArgumentException(detail.isEmpty() ? "Worker validation failed" : detail);
                    }
                }
                try (var output = Files.newInputStream(log)) {
                    byte[] value = output.readNBytes(1024 * 1024 + 1);
                    if (value.length > 1024 * 1024) throw new IOException("Worker reply exceeds size limit");
                    return value;
                }
            } finally {
                if (check.isAlive()) check.destroyForcibly();
            }
        } finally {
            Files.deleteIfExists(log);
        }
    }
}
