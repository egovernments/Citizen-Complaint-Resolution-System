package org.egov.userpreference.config;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spring Boot runs Flyway on startup with this service's own
 * {@code spring.flyway.*} settings.
 *
 * <p>Every other test runs with Flyway off and builds the schema from
 * {@code schema-test.sql}, so without this one nothing in {@code mvn test}
 * notices if Flyway stops running. That can happen silently: the
 * auto-configuration lives in a different module depending on the Spring Boot
 * line, and with only {@code flyway-core} on the classpath the application
 * still boots, just without migrating. A standalone run (the service's own
 * docker-compose.yml, {@code SPRING_FLYWAY_ENABLED=true}) then starts against
 * an empty database.
 *
 * <p>Only {@code locations} is overridden, because the real migration is
 * PostgreSQL-only; {@code blackbox/run.sh} applies that one to PostgreSQL. The
 * history table name, baseline and ordering flags all come from
 * {@code application.properties} unchanged.
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        // A database of its own, so the schema the other contexts build from
        // schema-test.sql cannot make this one look already migrated.
        "spring.datasource.url=jdbc:h2:mem:flywaywiring;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "spring.sql.init.mode=never",
        "spring.flyway.enabled=true",
        "spring.flyway.locations=classpath:db/flyway-wiring-test"
})
class FlywayWiringTest {

    private static final String HISTORY_TABLE = "digit_user_preferences_service_schema";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private Flyway flyway;

    @Test
    void migratesOnStartupIntoTheServiceNamespacedHistoryTable() {
        // The history table is namespaced per service because deployments share
        // one `egov` database; Flyway's default name would collide with siblings.
        // Only versioned rows are counted: on H2 Flyway also writes a
        // version-less "<< Flyway Schema Creation >>" marker, which is its own
        // bookkeeping rather than a migration.
        List<Map<String, Object>> history = jdbcTemplate.queryForList(
                "SELECT \"version\", \"success\" FROM \"" + HISTORY_TABLE + "\""
                        + " WHERE \"version\" IS NOT NULL ORDER BY \"installed_rank\"");

        assertEquals(1, history.size(), "exactly the one test migration is recorded: " + history);
        assertEquals("1", history.get(0).get("version"));
        assertEquals(Boolean.TRUE, history.get(0).get("success"));
    }

    @Test
    void leavesTheMigratedTableUsable() {
        Integer rows = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM user_preference", Integer.class);

        assertEquals(0, rows);
    }

    @Test
    void appliesTheServiceFlywaySettings() {
        // These three are what let the in-app Flyway adopt a database the Go
        // service created (baseline), take a migration merged out of version
        // order, and start despite an edited checksum on V20260205120000.
        assertEquals(HISTORY_TABLE, flyway.getConfiguration().getTable());
        assertTrue(flyway.getConfiguration().isBaselineOnMigrate(), "baseline-on-migrate");
        assertTrue(flyway.getConfiguration().isOutOfOrder(), "outOfOrder");
        assertFalse(flyway.getConfiguration().isValidateOnMigrate(), "validate-on-migrate");
    }
}
