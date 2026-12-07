package dev.temporalwork.manager;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;

final class OperationContracts {
    private static final ObjectNode CATALOG = load();

    private OperationContracts() {}

    static ObjectNode catalog() {
        return CATALOG.deepCopy();
    }

    static JsonNode configuration(String kind) {
        return CATALOG.path("operations").path(kind).path("configuration");
    }

    private static ObjectNode load() {
        try (var source = OperationContracts.class.getResourceAsStream("/activity-contracts-v1.json")) {
            return JsonValues.object(Documents.JSON.readTree(source), "activity contracts");
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
