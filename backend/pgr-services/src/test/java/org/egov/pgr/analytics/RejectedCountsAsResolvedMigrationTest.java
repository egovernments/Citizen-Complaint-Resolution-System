package org.egov.pgr.analytics;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** #2878: contract checks for the complaint_facts recreate that counts a standing rejection as resolved. */
public class RejectedCountsAsResolvedMigrationTest {

    private static final String DIR = "db/migration/main/";
    private static final String PREVIOUS = DIR + "V20260915000000__cumulative_escalation_ladder_facts.sql";
    private static final String MIGRATION = DIR + "V20261218000000__count_rejected_as_resolved.sql";
    private static final String FACTS_START = "DROP MATERIALIZED VIEW IF EXISTS complaint_facts CASCADE;";

    private static final String OLD_RESOLVED_AT =
            "min(entered_at) FILTER (WHERE status IN ('RESOLVED','CLOSEDAFTERRESOLUTION')) AS resolved_at,";
    // Resolved: the first time, as before. Rejected: only while it is the current state (a reopened
    // rejection drops out), timed from the event that entered a rejected status, so a comment or a
    // rating on a rejected complaint does not move it.
    private static final String NEW_RESOLVED_AT =
            "least(min(entered_at) FILTER (WHERE status IN ('RESOLVED','CLOSEDAFTERRESOLUTION')), "
            + "CASE WHEN bool_or(is_current_state AND status IN ('REJECTED','CLOSEDAFTERREJECTION')) "
            + "THEN max(entered_at) FILTER (WHERE status IN ('REJECTED','CLOSEDAFTERREJECTION') "
            + "AND coalesce(previous_status,'') NOT IN ('REJECTED','CLOSEDAFTERREJECTION')) END) AS resolved_at,";

    /**
     * A materialized view can only be replaced whole, so the migration repeats some 300 lines to
     * change one expression. Hold the copy to the definition it replaces: any other difference is
     * a silent change to every dashboard KPI.
     */
    @Test
    public void factsDefinitionDiffersFromThePreviousOneOnlyInResolvedAt() throws IOException {
        String before = factsDefinition(PREVIOUS);
        String after = factsDefinition(MIGRATION);

        assertEquals(1, occurrences(before, OLD_RESOLVED_AT),
                "the previous definition must set resolved_at exactly once, from the resolved statuses only");
        String expected = before.replace(OLD_RESOLVED_AT, NEW_RESOLVED_AT);
        assertTrue(expected.equals(after),
                "complaint_facts must match the previous definition except for resolved_at; "
                        + firstDifference(expected, after));
    }

    /** complaint_facts is built FROM complaint_events; dropping events would cascade to facts. */
    @Test
    public void leavesTheEventsGrainAlone() throws IOException {
        String sql = code(MIGRATION);
        assertFalse(sql.contains("MATERIALIZED VIEW complaint_events"),
                "only complaint_facts changes; complaint_events must not be dropped or recreated");
        assertEquals(1, occurrences(sql, "CREATE MATERIALIZED VIEW complaint_facts AS"));
    }

    /** The complaint_facts statements of a migration: comments dropped, whitespace collapsed. */
    private String factsDefinition(String resource) throws IOException {
        String sql = code(resource);
        int start = sql.indexOf(FACTS_START);
        assertTrue(start >= 0, resource + " must recreate complaint_facts");
        return sql.substring(start);
    }

    private String code(String resource) throws IOException {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(in, resource + " must be packaged as a classpath resource");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8)
                    .replaceAll("--[^\\n]*", "")
                    .replaceAll("\\s+", " ")
                    .replace("( ", "(")
                    .replace(" )", ")")
                    .trim();
        }
    }

    private String firstDifference(String expected, String actual) {
        int at = 0;
        while (at < expected.length() && at < actual.length() && expected.charAt(at) == actual.charAt(at)) at++;
        return "first difference at " + at + ": expected \"" + window(expected, at) + "\" but was \"" + window(actual, at) + "\"";
    }

    private String window(String text, int at) {
        return text.substring(Math.max(0, at - 40), Math.min(text.length(), at + 80));
    }

    private int occurrences(String haystack, String needle) {
        int count = 0;
        for (int at = 0; (at = haystack.indexOf(needle, at)) >= 0; at += needle.length()) {
            count++;
        }
        return count;
    }
}
