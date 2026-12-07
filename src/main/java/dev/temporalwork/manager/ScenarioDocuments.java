package dev.temporalwork.manager;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

final class ScenarioDocuments {
    private ScenarioDocuments() {}

    static ObjectNode unpack(byte[] source) throws IOException {
        var documents = Documents.JSON.createObjectNode();
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        var yaml = new Yaml(new SafeConstructor(options));
        for (var entry : ScenarioBundle.read(source, false).entrySet()) {
            String path = entry.getKey();
            if (!path.matches("(?i).+\\.(ya?ml|json)")) continue;
            String content = new String(entry.getValue(), StandardCharsets.UTF_8);
            try {
                var value = path.matches("(?i).+\\.json")
                        ? Documents.JSON.readTree(content) : Documents.JSON.valueToTree(yaml.load(content));
                documents.set(path, value);
            } catch (IOException | RuntimeException invalidDocument) {
                documents.putObject(path).put("unparsed_source", content);
            }
        }
        return documents;
    }
    static ScenarioStore.Source replace(ScenarioStore.Revision revision, ObjectNode changes) throws IOException {
        if (changes.isEmpty()) throw new IllegalArgumentException("Supply at least one document");
        var files = ScenarioBundle.read(revision.source(), false);
        for (var entry : changes.properties()) {
            String path = ScenarioBundle.path(entry.getKey());
            if (!path.matches("(?i).+\\.(ya?ml|json)")) {
                throw new IllegalArgumentException("Document must be YAML or JSON: " + path);
            }
            if (path.equals(revision.entry()) && !entry.getValue().isObject()) {
                throw new IllegalArgumentException("Entry scenario must be an object");
            }
            files.put(path, Documents.JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(entry.getValue()));
        }
        byte[] source = ScenarioBundle.zip(files);
        ScenarioBundle.read(source, false);
        return new ScenarioStore.Source(revision.entry(), source);
    }

}
