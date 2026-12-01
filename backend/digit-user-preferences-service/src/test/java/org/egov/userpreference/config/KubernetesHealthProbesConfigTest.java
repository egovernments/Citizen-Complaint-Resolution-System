package org.egov.userpreference.config;

import org.assertj.core.api.AbstractStringAssert;
import org.junit.jupiter.api.Test;
import org.springframework.boot.cloud.CloudPlatform;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Health probes follow the platform, as they did on Spring Boot 3. Off by default, so /health
 * keeps its Boot 3 body; on when the service runs on Kubernetes (the {@code #---} document at
 * the end of application.properties). Spring Boot 4 would otherwise turn them on everywhere.
 *
 * <p>Reads the production src/main/resources/application.properties through Spring Boot's own
 * config-data loader, with a controlled system environment, so the result does not depend on
 * where the build runs. Every case also checks a setting from the file's main document: Boot
 * ignores a {@code #---} that has a comment right next to it, and the whole file then loads only
 * on Kubernetes.
 */
class KubernetesHealthProbesConfigTest {

    private static final String PROBES = "management.endpoint.health.probes.enabled";
    private static final String SSL = "management.health.ssl.enabled";
    private static final String MAIN_DOCUMENT_KEY = "management.endpoints.web.base-path";

    private static StandardEnvironment load(Map<String, Object> properties, Map<String, Object> systemEnvironment) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        systemEnvironment));
        Map<String, Object> test = new HashMap<>(properties);
        test.put("spring.config.location", "file:src/main/resources/application.properties");
        environment.getPropertySources().addFirst(new MapPropertySource("test", test));
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        return environment;
    }

    private static AbstractStringAssert<?> property(StandardEnvironment environment, String key) {
        return assertThat(environment.getProperty(key)).as("%s from %s", key, environment.getPropertySources());
    }

    private static void assertMainDocumentLoaded(StandardEnvironment environment) {
        property(environment, MAIN_DOCUMENT_KEY).isEqualTo("/");
    }

    @Test
    void probesAndSslIndicatorAreOffOutsideKubernetes() {
        StandardEnvironment environment = load(Map.of(), Map.of());
        assertMainDocumentLoaded(environment);

        assertThat(CloudPlatform.getActive(environment)).isNull();
        property(environment, PROBES).isEqualTo("false");
        property(environment, SSL).isEqualTo("false");
    }

    @Test
    void probesAreOnWhenKubernetesIsDetectedFromThePodEnvironment() {
        StandardEnvironment environment = load(Map.of(),
                Map.of("KUBERNETES_SERVICE_HOST", "10.96.0.1", "KUBERNETES_SERVICE_PORT", "443"));
        assertMainDocumentLoaded(environment);

        assertThat(CloudPlatform.getActive(environment)).isEqualTo(CloudPlatform.KUBERNETES);
        property(environment, PROBES).isEqualTo("true");
        property(environment, SSL).isEqualTo("false");
    }

    @Test
    void probesAreOnWhenTheCloudPlatformIsSetToKubernetes() {
        StandardEnvironment environment = load(Map.of("spring.main.cloud-platform", "kubernetes"), Map.of());
        assertMainDocumentLoaded(environment);

        property(environment, PROBES).isEqualTo("true");
        property(environment, SSL).isEqualTo("false");
    }

    @Test
    void probesStayOffOnOtherCloudPlatforms() {
        StandardEnvironment environment = load(Map.of("spring.main.cloud-platform", "cloud_foundry"), Map.of());
        assertMainDocumentLoaded(environment);

        property(environment, PROBES).isEqualTo("false");
    }
}
