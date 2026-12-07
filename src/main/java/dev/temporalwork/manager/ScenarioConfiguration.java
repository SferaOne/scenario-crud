package dev.temporalwork.manager;

import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Path;
import java.sql.SQLException;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ScenarioSettings.class)
class ScenarioConfiguration {
    @Bean
    @DependsOnDatabaseInitialization
    ScenarioStore store(DataSource dataSource, ScenarioSettings settings, Environment environment)
            throws SQLException, IOException {
        String host = environment.getRequiredProperty("server.address");
        if (!InetAddress.getByName(host).isLoopbackAddress() && settings.apiToken().isBlank()) {
            throw new IllegalArgumentException("SCENARIO_API_TOKEN is required outside loopback");
        }
        return new ScenarioStore(dataSource);
    }

    @Bean WorkerExecutable workerExecutable(ScenarioSettings settings) {
        return new WorkerExecutable(configuredPath(settings.workerJar()));
    }

    @Bean ReleaseBuilder releaseBuilder(ScenarioSettings settings, WorkerExecutable worker) throws IOException {
        return new ReleaseBuilder(configuredPath(settings.deploymentProfile()), worker);
    }

    @Bean WebMvcConfigurer cors(ScenarioSettings settings) {
        return new WebMvcConfigurer() {
            @Override public void addCorsMappings(CorsRegistry registry) {
                registry.addMapping("/api/**")
                        .allowedOrigins(settings.allowedOrigins().toArray(String[]::new))
                        .allowedHeaders("Content-Type", "Authorization", "X-Connections-Token")
                        .allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");
            }
        };
    }

    @Bean Jackson2ObjectMapperBuilderCustomizer scenarioJson() {
        return builder -> builder.featuresToEnable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .postConfigurer(mapper -> {
                    mapper.getFactory().setStreamReadConstraints(StreamReadConstraints.builder()
                            .maxStringLength(ScenarioRequestBodyAdvice.BODY_LIMIT).build());
                    mapper.coercionConfigFor(LogicalType.Textual)
                            .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                            .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                            .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
                });
    }
    private static Path configuredPath(String value) {
        return value == null || value.isBlank() ? null : Path.of(value);
    }
}
