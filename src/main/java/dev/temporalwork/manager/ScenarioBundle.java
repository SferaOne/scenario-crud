package dev.temporalwork.manager;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

public final class ScenarioBundle {
    public static final int SOURCE_LIMIT = 24 * 1024 * 1024;
    public static final int RELEASE_LIMIT = 128 * 1024 * 1024;
    public static final String INDEX = "managed-release-index.json";

    static final String WORKER_README = "managed-worker-readme.txt";

    private ScenarioBundle() {}

    public static String path(String name) {
        if (name.isBlank() || name.startsWith("/") || name.contains("\\") || name.contains(":")
                || name.length() > 250 || name.chars().anyMatch(c -> c < 32)
                || !Path.of(name).normalize().toString().equals(name) || name.startsWith("../") ||
                name.equals("..") || name.equals(".")) {
            throw new IllegalArgumentException("Invalid bundle path: " + name);
        }
        return name;
    }

    public static String entry(String name) {
        path(name);
        if (!name.matches("(?i).+\\.ya?ml")) throw new IllegalArgumentException("Entry must be a YAML scenario");
        return name;
    }

    public static Map<String, byte[]> read(byte[] archive, boolean trusted) throws IOException {
        int limit = trusted ? RELEASE_LIMIT : SOURCE_LIMIT;
        if (archive == null || archive.length > limit) throw new IllegalArgumentException("ZIP exceeds size limit");
        int total = 0;
        Map<String, byte[]> files = new LinkedHashMap<>();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(archive), StandardCharsets.UTF_8)) {
            for (ZipEntry item; (item = zip.getNextEntry()) != null; ) {
                if (item.isDirectory()) continue;
                String name = path(item.getName());
                if (!trusted && (!name.matches("(?i).+\\.(ya?ml|json|jslt|docx|desc|txt)")
                        || name.equals(INDEX) || name.equals(WORKER_README) || name.equals(WorkerPackage.MANIFEST) || name.matches("managed-worker-[0-9]+\\.yaml")
                        || name.startsWith("managed-plugins/"))) {
                    throw new IllegalArgumentException("File is not allowed in source bundle: " + name);
                }
                if (files.size() >= 256) throw new IllegalArgumentException("Too many ZIP files");
                byte[] data = zip.readNBytes(limit - total + 1);
                total += data.length;
                if (total > limit) throw new IllegalArgumentException("Unpacked ZIP exceeds size limit");
                if (files.putIfAbsent(name, data) != null) throw new IllegalArgumentException("Duplicate ZIP file: " + name);
            }
        }
        if (files.isEmpty()) throw new IllegalArgumentException("ZIP contains no files");
        return files;
    }

    public static byte[] zip(Map<String, byte[]> files) throws IOException {
        int total = 0;
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            for (var entry : files.entrySet()) {
                total += entry.getValue().length;
                if (total > RELEASE_LIMIT) throw new IllegalArgumentException("Release exceeds size limit");
                zip.putNextEntry(new ZipEntry(path(entry.getKey())));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    public static void write(Path root, Map<String, byte[]> files) throws IOException {
        for (var entry : files.entrySet()) {
            Path file = root.resolve(path(entry.getKey()));
            Files.createDirectories(file.getParent());
            Files.write(file, entry.getValue());
        }
    }

    public static void purge(Path directory) throws IOException {
        try (var files = Files.walk(directory)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
        }
    }
}
