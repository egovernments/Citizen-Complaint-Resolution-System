package org.egov.config.config;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.TestPropertySource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Boots the application with the PRODUCTION application.properties as its only config file
 * (the test application.properties is not loaded; only the database URLs are pointed at
 * in-memory H2), so every production property key must still bind under the Spring Boot
 * version in use. Flyway runs at startup, as it does in production when
 * SPRING_FLYWAY_ENABLED is left at its default, using a test-only H2-compatible migration;
 * the real Postgres migration is applied by the black-box suite.
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.config.location=file:src/main/resources/application.properties",
        "spring.datasource.url=jdbc:h2:mem:prodprops_app;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.flyway.url=jdbc:h2:mem:prodprops_flyway;DB_CLOSE_DELAY=-1",
        "spring.flyway.user=sa",
        "spring.flyway.password=",
        "spring.flyway.locations=classpath:db/flyway-h2-test"
})
class ProductionPropertiesBootTest {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private ApplicationConfig applicationConfig;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void flywayRunsAtStartupWithTheProductionSettings() throws Exception {
        assertThat(context.getBeanNamesForType(Flyway.class))
                .as("Flyway auto-configuration must be active").hasSize(1);
        Flyway flyway = context.getBean(Flyway.class);
        assertThat(flyway.getConfiguration().isOutOfOrder()).isTrue();
        assertThat(flyway.getConfiguration().isBaselineOnMigrate()).isTrue();
        assertThat(flyway.getConfiguration().isValidateOnMigrate()).isFalse();

        MigrationInfo[] applied = flyway.info().applied();
        assertThat(applied).hasSize(1);
        assertThat(applied[0].getVersion().getVersion()).isEqualTo("1");
        assertThat(applied[0].getState().isApplied()).isTrue();
        assertThat(applied[0].getState().isFailed()).isFalse();

        try (Connection c = DriverManager.getConnection("jdbc:h2:mem:prodprops_flyway;DB_CLOSE_DELAY=-1", "sa", "");
             ResultSet rs = c.createStatement().executeQuery("SELECT COUNT(*) FROM flyway_probe")) {
            rs.next();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }
    }

    @Test
    void theMainMigrationIsDiscoveredByFlyway() {
        Flyway flyway = Flyway.configure()
                .dataSource("jdbc:h2:mem:discover_main;DB_CLOSE_DELAY=-1", "sa", "")
                .locations("classpath:db/migration/main")
                .load();
        MigrationInfo[] pending = flyway.info().pending();
        assertThat(Arrays.stream(pending).map(m -> m.getVersion().getVersion()))
                .containsExactly("20260302000000");
        assertThat(pending[0].getDescription()).isEqualTo("create eg config data");
        assertThat(pending[0].getScript()).isEqualTo("V20260302000000__create_eg_config_data.sql");
    }

    @Test
    void appPropertiesBind() {
        assertThat(applicationConfig.getDefaultLimit()).isEqualTo(10);
        assertThat(applicationConfig.getDefaultOffset()).isEqualTo(0);
        assertThat(applicationConfig.getTimeZone()).isEqualTo("UTC");
    }

    @Test
    void jacksonPropertiesBindToTheInjectedObjectMapper() {
        assertThat(objectMapper.isEnabled(SerializationFeature.FAIL_ON_EMPTY_BEANS))
                .as("spring.jackson.serialization.fail-on-empty-beans=false").isFalse();
        assertThat(objectMapper.isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES))
                .as("Spring Boot's default").isFalse();
    }
}
