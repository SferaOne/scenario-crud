package dev.temporalwork.manager;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class OpenApiCatalogTest {
    @Test
    void importsParametersAndRecursiveSchemas() {
        var plan = OpenApiCatalog.parse("""
                openapi: 3.0.3
                info: {title: Parties}
                servers: [{url: 'http://localhost:8090/v1'}]
                paths:
                  /parties/{id}:
                    parameters:
                      - {name: id, in: path, required: true, schema: {type: string}}
                    put:
                      operationId: save-party
                      requestBody:
                        content:
                          application/json:
                            schema: {$ref: '#/components/schemas/Party'}
                      responses:
                        '201':
                          content:
                            application/json:
                              schema: {$ref: '#/components/schemas/Party'}
                components:
                  schemas:
                    Party:
                      type: object
                      properties:
                        active: {type: boolean, nullable: true}
                        child: {$ref: '#/components/schemas/Party'}
                """);
        assertEquals("http://localhost:8090", plan.preview().server());
        assertEquals("/v1/parties/{id}", plan.preview().operations().getFirst().url());
        var contracts = plan.methods().get("save-party").path("contracts");
        assertTrue(contracts.at("/parameters/0/required").asBoolean());
        var request = contracts.path("request");
        assertEquals("#/$defs/openApiRef1", request.path("$ref").asText());
        assertEquals("#/$defs/openApiRef1", request.at("/$defs/openApiRef1/properties/child/$ref").asText());
        assertEquals("null", request.at("/$defs/openApiRef1/properties/active/type/1").asText());
        assertEquals(request, contracts.at("/responses/201"));
    }

    @Test
    void refusesExternalReference() {
        assertThrows(IllegalArgumentException.class, () -> OpenApiCatalog.parse("""
                openapi: 3.1.0
                paths:
                  /party: {$ref: 'https://example.test/other.yaml'}
                """));
    }
}
