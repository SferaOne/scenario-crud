package dev.temporalwork.manager;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

@ConfigurationProperties("scenario")
record ScenarioSettings(String apiToken, String connectionsToken, List<String> allowedOrigins, String deploymentProfile,
                        String workerJar, String activityCatalogLock) {}
