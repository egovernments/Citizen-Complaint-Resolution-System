package org.egov.pgr.upgrade;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Applies every db/migration/main script with the Flyway library on the classpath (the one the
 * app itself runs when SPRING_FLYWAY_ENABLED=true), against a real PostgreSQL, into a fresh
 * schema. The analytics views read other services' tables, so their DDL is created first from
 * blackbox/sql/external-tables.sql.
 *
 * <p>Runs only with {@code -Donboarding.test.jdbc=jdbc:postgresql://host:port/db} (user postgres,
 * password onboarding-test-only), the same switch as the module's other Postgres tests.
 */
class FlywayMigrationsPostgresTest {

    private String url;
    private String schema;
    private JdbcTemplate admin;

    @BeforeEach
    void schema() throws Exception {
        url = System.getProperty("onboarding.test.jdbc");
        assumeTrue(url != null, "set -Donboarding.test.jdbc to run");
        schema = "fw_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        admin = new JdbcTemplate(new DriverManagerDataSource(url, "postgres", "onboarding-test-only"));
        admin.execute("CREATE SCHEMA " + schema);
        String external = Files.readString(Path.of("blackbox/sql/external-tables.sql")).replace("public.", schema + ".");
        admin.execute(external);
    }

    @AfterEach
    void drop() {
        if (admin != null && schema != null) admin.execute("DROP SCHEMA " + schema + " CASCADE");
    }

    @Test
    void everyMigrationAppliesCleanlyOnPostgres() throws Exception {
        List<String> scripts;
        try (Stream<Path> files = Files.list(Path.of("src/main/resources/db/migration/main"))) {
            scripts = files.map(p -> p.getFileName().toString()).filter(n -> n.matches("V.*__.*\\.sql")).sorted()
                    .collect(Collectors.toList());
        }
        Flyway flyway = Flyway.configure()
                .dataSource(url, "postgres", "onboarding-test-only")
                .schemas(schema)
                .table("pgr_services_schema")
                .locations("classpath:db/migration/main")
                .baselineOnMigrate(true)
                .outOfOrder(true)
                .load();
        flyway.migrate();

        MigrationInfo[] applied = flyway.info().applied();
        List<String> versioned = Arrays.stream(applied).filter(m -> m.getScript().endsWith(".sql"))
                .map(MigrationInfo::getScript).sorted().collect(Collectors.toList());
        assertEquals(scripts, versioned);
        assertTrue(Arrays.stream(applied).allMatch(m -> m.getState().isApplied() && !m.getState().isFailed()),
                Arrays.toString(applied));

        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(url + "?currentSchema=" + schema,
                "postgres", "onboarding-test-only"));
        assertEquals(List.of("complaint_events", "complaint_facts", "pgr_mv_dimension", "pgr_mv_kpi", "pgr_mv_monthly",
                        "pgr_mv_monthly_source"),
                jdbc.queryForList("select matviewname from pg_matviews where schemaname = ? order by 1", String.class, schema));
        // the views refresh concurrently in production, which needs their unique indexes
        jdbc.execute("REFRESH MATERIALIZED VIEW CONCURRENTLY complaint_events");
        jdbc.execute("REFRESH MATERIALIZED VIEW CONCURRENTLY complaint_facts");
        assertEquals(0, jdbc.queryForObject("select count(*) from eg_pgr_service_v2", Integer.class));
    }
}
