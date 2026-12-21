package org.egov.pgr.analytics;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * #2878, against PostgreSQL: which complaints the dashboard counts as resolved once a rejection does.
 * Builds both grains from the real migrations over minimal copies of the tables they read, in a
 * schema of its own that is dropped afterwards.
 *
 * Runs only with -Dpgr.analytics.test.jdbc=jdbc:postgresql://127.0.0.1:5432/postgres?user=postgres&password=...
 */
public class ComplaintFactsRejectionPostgresTest {

    private static final String DIR = "db/migration/main/";
    private static final String TENANT = "pg.citya";
    private static final long HOUR = 3_600_000L;
    private static final long FILED = 1_780_000_000_000L;   // mid-2026: every open complaint is long past its SLA
    private static final long SLA = 4 * HOUR;

    // Only the columns complaint_events and complaint_facts read from other services' tables.
    private static final String SOURCE_TABLES = String.join("\n",
            "CREATE TABLE eg_pgr_service_v2 (id varchar(64) PRIMARY KEY, tenantid varchar(256), servicecode varchar(256),",
            "  servicerequestid varchar(256), description text, accountid varchar(256), rating smallint,",
            "  source varchar(256), active boolean, createdby varchar(256), createdtime bigint);",
            "CREATE TABLE eg_pgr_address_v2 (parentid varchar(64), locality varchar(128), city varchar(128),",
            "  pincode varchar(16), latitude numeric(9,6), longitude numeric(10,7));",
            "CREATE TABLE boundary_relationship (code varchar(64), tenantid varchar(64), hierarchytype varchar(64),",
            "  boundarytype varchar(64), ancestralmaterializedpath text);",
            "CREATE TABLE boundary_hierarchy (tenantid varchar(64), hierarchytype varchar(64), boundaryhierarchy jsonb);",
            "CREATE TABLE eg_mdms_data (id varchar(64), tenantid varchar(255), schemacode varchar(255), data jsonb,",
            "  isactive boolean);",
            "CREATE TABLE eg_user (uuid varchar(36), type varchar(50));",
            "CREATE TABLE eg_wf_businessservice_v2 (tenantid varchar(128), businessservice varchar(256),",
            "  businessservicesla bigint);",
            "CREATE TABLE eg_wf_state_v2 (uuid varchar(256) PRIMARY KEY, state varchar(256), seq integer, sla bigint,",
            "  isterminatestate boolean);",
            "CREATE TABLE eg_wf_processinstance_v2 (id varchar(64) PRIMARY KEY, tenantid varchar(128),",
            "  businessservice varchar(128), businessid varchar(128), action varchar(128), status varchar(256),",
            "  comment varchar(1024), assigner varchar(128), createdtime bigint, rating smallint, escalated boolean);",
            "CREATE TABLE eg_wf_assignee_v2 (processinstanceid varchar(64), assignee varchar(128));");

    /** One workflow step: the action, the state it leads to, and hours after filing. */
    private record Step(String action, String state, int hour) {}

    private static Step step(String action, String state, int hour) { return new Step(action, state, hour); }

    private static final Step APPLY = step("APPLY", "PENDINGFORASSIGNMENT", 0);

    // Every way a complaint reaches, leaves or never reaches a rejection.
    private static final Map<String, List<Step>> COMPLAINTS = complaints();

    private static Map<String, List<Step>> complaints() {
        Map<String, List<Step>> c = new LinkedHashMap<>();
        c.put("open", List.of(APPLY));
        c.put("resolved", List.of(APPLY, step("ASSIGN", "PENDINGATLME", 1), step("RESOLVE", "RESOLVED", 2)));
        c.put("rejected-on-time", List.of(APPLY, step("REJECT", "REJECTED", 1)));
        c.put("rejected-late", List.of(APPLY, step("REJECT", "REJECTED", 6)));
        c.put("rejected-commented-rated", List.of(APPLY, step("REJECT", "REJECTED", 1),
                step("COMMENT", "REJECTED", 5), step("RATE", "CLOSEDAFTERREJECTION", 6)));
        c.put("rejected-reopened", List.of(APPLY, step("REJECT", "REJECTED", 1),
                step("REOPEN", "PENDINGFORASSIGNMENT", 2)));
        c.put("rejected-reopened-resolved", List.of(APPLY, step("REJECT", "REJECTED", 1),
                step("REOPEN", "PENDINGFORASSIGNMENT", 2), step("ASSIGN", "PENDINGATLME", 3),
                step("RESOLVE", "RESOLVED", 9)));
        c.put("rejected-reopened-rejected", List.of(APPLY, step("REJECT", "REJECTED", 1),
                step("REOPEN", "PENDINGFORASSIGNMENT", 2), step("REJECT", "REJECTED", 7)));
        c.put("resolved-reopened", List.of(APPLY, step("ASSIGN", "PENDINGATLME", 1),
                step("RESOLVE", "RESOLVED", 2), step("REOPEN", "PENDINGFORASSIGNMENT", 3)));
        c.put("resolved-reopened-rejected", List.of(APPLY, step("ASSIGN", "PENDINGATLME", 1),
                step("RESOLVE", "RESOLVED", 2), step("REOPEN", "PENDINGFORASSIGNMENT", 3),
                step("REJECT", "REJECTED", 7)));
        c.put("cancelled", List.of(APPLY, step("CANCEL", "CANCELLED", 1)));
        return c;
    }

    private static final List<String> NEWLY_RESOLVED =
            List.of("rejected-on-time", "rejected-late", "rejected-commented-rated", "rejected-reopened-rejected");

    @Test
    public void aStandingRejectionCountsAsResolvedAndNothingElseMoves() throws Exception {
        String url = System.getProperty("pgr.analytics.test.jdbc");
        assumeTrue(url != null, "set -Dpgr.analytics.test.jdbc to run against PostgreSQL");
        String schema = "facts_2878_" + UUID.randomUUID().toString().replace("-", "");

        try (Connection db = DriverManager.getConnection(url); Statement sql = db.createStatement()) {
            sql.execute("CREATE SCHEMA " + schema);
            try {
                sql.execute("SET search_path TO " + schema);
                sql.execute(SOURCE_TABLES);
                sql.execute(timezoneView());
                sql.execute(migration("V20260915000000__cumulative_escalation_ladder_facts.sql"));
                seed(sql);
                sql.execute("REFRESH MATERIALIZED VIEW complaint_events");
                sql.execute("REFRESH MATERIALIZED VIEW complaint_facts");
                Map<String, Map<String, Object>> before = facts(sql);

                sql.execute(migration("V20261218000000__count_rejected_as_resolved.sql"));
                Map<String, Map<String, Object>> after = facts(sql);

                assertEquals(COMPLAINTS.keySet(), after.keySet(), "one fact row per complaint");

                // A rejection that stands is the resolution, timed from the rejection itself.
                assertResolved(after, "rejected-on-time", 1, false);
                assertResolved(after, "rejected-late", 6, true);          // 6h against a 4h SLA
                assertResolved(after, "rejected-commented-rated", 1, false);   // not the comment (5h) or rating (6h)
                assertResolved(after, "rejected-reopened-rejected", 7, true);  // the rejection that stands
                for (String id : NEWLY_RESOLVED) {
                    assertEquals(false, before.get(id).get("is_resolved"), id + " was not resolved before");
                    assertEquals(false, after.get(id).get("is_open"), id + " is closed");
                }

                // A reopened rejection is open again: not resolved, and nothing to time.
                Map<String, Object> reopened = after.get("rejected-reopened");
                assertEquals(true, reopened.get("is_open"), "a reopened rejection is open again");
                assertEquals(false, reopened.get("is_resolved"), "a reopened rejection is not resolved");
                assertNull(reopened.get("resolved_at"), "a reopened rejection has no resolved_at");
                assertNull(reopened.get("resolution_ms"), "a reopened rejection has no resolution time");

                // Resolution keeps its old meaning, including after an overturned rejection.
                assertResolved(after, "resolved", 2, false);
                assertResolved(after, "rejected-reopened-resolved", 9, true);
                // An earlier resolution survives a reopen. A later rejection closes the complaint
                // but does not replace the 2h resolution with a 7h SLA breach (#2878).
                assertEquals(true, after.get("resolved-reopened").get("is_open"));
                assertEquals(true, after.get("resolved-reopened").get("is_resolved"));
                assertResolved(after, "resolved-reopened-rejected", 2, false);
                assertEquals(false, after.get("resolved-reopened-rejected").get("is_open"));
                assertEquals("REJECTED", after.get("resolved-reopened-rejected").get("application_status"));
                assertEquals(false, after.get("cancelled").get("is_resolved"), "cancelled is still not resolved");

                // Only rejections without an earlier resolution change.
                for (String id : COMPLAINTS.keySet()) {
                    if (!NEWLY_RESOLVED.contains(id)) {
                        assertEquals(before.get(id), after.get(id), id + " must not change");
                    }
                }

                // The count the Resolved KPIs filter on: closed and resolved.
                assertEquals(3L, resolvedCount(before), "three closed complaints with a resolution");
                assertEquals(7L, resolvedCount(after), "the same three plus four newly counted rejections");
            } finally {
                sql.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    private void assertResolved(Map<String, Map<String, Object>> facts, String id, int hour, boolean breached) {
        Map<String, Object> fact = facts.get(id);
        assertEquals(true, fact.get("is_resolved"), id + " is resolved");
        assertEquals(FILED + hour * HOUR, fact.get("resolved_at"), id + " resolved_at");
        assertEquals(hour * HOUR, fact.get("resolution_ms"), id + " resolution_ms");
        assertEquals(breached, fact.get("sla_breached"), id + " sla_breached against a " + SLA / HOUR + "h SLA");
    }

    private long resolvedCount(Map<String, Map<String, Object>> facts) {
        return facts.values().stream()
                .filter(f -> Boolean.FALSE.equals(f.get("is_open")) && Boolean.TRUE.equals(f.get("is_resolved")))
                .count();
    }

    private Map<String, Map<String, Object>> facts(Statement sql) throws SQLException {
        Map<String, Map<String, Object>> facts = new LinkedHashMap<>();
        try (ResultSet rs = sql.executeQuery("SELECT service_request_id, application_status, is_open, is_resolved, "
                + "resolved_at, resolution_ms, sla_breached, is_reopened, was_rejected, resolved_date "
                + "FROM complaint_facts ORDER BY service_request_id")) {
            while (rs.next()) {
                Map<String, Object> fact = new LinkedHashMap<>();
                for (String column : List.of("application_status", "is_open", "is_resolved", "resolved_at",
                        "resolution_ms", "sla_breached", "is_reopened", "was_rejected", "resolved_date")) {
                    fact.put(column, rs.getObject(column));
                }
                facts.put(rs.getString("service_request_id"), fact);
            }
        }
        return facts;
    }

    private void seed(Statement sql) throws SQLException {
        sql.execute("INSERT INTO eg_wf_businessservice_v2 VALUES ('pg', 'PGR', " + SLA + ")");
        int seq = 0;
        for (String state : List.of("PENDINGFORASSIGNMENT", "PENDINGATLME", "REJECTED", "RESOLVED",
                "CLOSEDAFTERREJECTION", "CLOSEDAFTERRESOLUTION", "CANCELLED")) {
            boolean terminal = !state.startsWith("PENDING");
            sql.execute("INSERT INTO eg_wf_state_v2 VALUES ('state-" + state + "', '" + state + "', " + (++seq)
                    + ", NULL, " + terminal + ")");
        }
        for (Map.Entry<String, List<Step>> complaint : COMPLAINTS.entrySet()) {
            String id = complaint.getKey();
            sql.execute("INSERT INTO eg_pgr_service_v2 VALUES ('pgr-" + id + "', '" + TENANT + "', 'Pothole', '" + id
                    + "', 'A pothole', 'citizen-1', NULL, 'web', true, 'citizen-1', " + FILED + ")");
            int n = 0;
            for (Step s : complaint.getValue()) {
                sql.execute("INSERT INTO eg_wf_processinstance_v2 VALUES ('" + id + "-" + (++n) + "', '" + TENANT
                        + "', 'PGR', '" + id + "', '" + s.action() + "', 'state-" + s.state() + "', NULL, 'employee-1', "
                        + (FILED + s.hour() * HOUR) + ", NULL, false)");
            }
        }
    }

    /** The tenant-timezone view both grains join, cut out of the migration that defines it. */
    private String timezoneView() throws IOException {
        String sql = migration("V20260810000000__tenant_business_calendar_grains.sql");
        int start = sql.indexOf("DROP VIEW IF EXISTS pgr_dashboard_tenant_timezone CASCADE;");
        int end = sql.indexOf("-- ---- grain 1: complaint_events");
        assertTrue(start >= 0 && end > start, "the timezone view must precede the grains in its migration");
        return sql.substring(start, end);
    }

    private String migration(String name) throws IOException {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(DIR + name)) {
            assertNotNull(in, name + " must be packaged as a classpath resource");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
