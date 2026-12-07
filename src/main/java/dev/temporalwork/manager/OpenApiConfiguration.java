package dev.temporalwork.manager;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class OpenApiConfiguration {
    private static final String API_TOKEN = "scenarioApiToken";
    private static final String CONNECTION_TOKEN = "connectionsToken";

    @Bean OpenAPI scenarioOpenApi(ScenarioSettings settings) {
        var components = new Components();
        if (!settings.apiToken().isBlank()) {
            components.addSecuritySchemes(API_TOKEN, new SecurityScheme()
                    .type(SecurityScheme.Type.HTTP).scheme("bearer").description("SCENARIO_API_TOKEN"));
        }
        if (!settings.connectionsToken().isBlank()) {
            components.addSecuritySchemes(CONNECTION_TOKEN, new SecurityScheme()
                    .type(SecurityScheme.Type.APIKEY).in(SecurityScheme.In.HEADER)
                    .name("X-Connections-Token").description("SCENARIO_CONNECTIONS_TOKEN"));
        }
        return new OpenAPI()
                .info(new Info().title("Scenario Management API").version("v1")
                        .description("Scenario versions, validation, worker publication and connection settings"))
                .components(components);
    }

    @Bean OpenApiCustomizer scenarioOperationAuth(ScenarioSettings settings) {
        boolean secured = !settings.apiToken().isBlank();
        return api -> api.getPaths().forEach((path, item) -> item.readOperationsMap().forEach((method, operation) -> {
            if (!path.startsWith("/api/v1/")) return;
            var requirement = new SecurityRequirement();
            if (secured) requirement.addList(API_TOKEN);
            if (path.startsWith("/api/v1/connections/") && !path.equals("/api/v1/connections/openapi/preview") && !settings.connectionsToken().isBlank()) requirement.addList(CONNECTION_TOKEN);
            if (!requirement.isEmpty()) operation.addSecurityItem(requirement);
        }));
    }
}
