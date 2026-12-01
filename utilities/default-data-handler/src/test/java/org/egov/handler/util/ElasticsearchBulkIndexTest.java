package org.egov.handler.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.egov.support.RecordingStubServer.Recorded;
import org.egov.support.Seeds;
import org.egov.support.StubbedContextTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Elasticsearch bulk call the create-tenant consumer would make last (it is not reached
 * today, because the consumer stops on the missing WelcomeEmail.HTML). Pins its URL, headers and
 * NDJSON body, including the {@code application/json;charset=UTF-8} content type that Spring 6
 * spelled {@code MediaType.APPLICATION_JSON_UTF8}.
 */
class ElasticsearchBulkIndexTest extends StubbedContextTestBase {

    @Autowired
    private ElasticsearchUtil elasticsearchUtil;

    @Test
    void createDefaultRecords_postsOneNdjsonBulkRequest_withBasicAuthAndUtf8Json() {
        String tenant = "ddhes";
        elasticsearchUtil.createDefaultRecords(tenant);

        List<Recorded> calls = STUB.requests(r -> r.path().equals("/_bulk") && r.body().contains("\"" + tenant + "\""));
        assertEquals(1, calls.size());
        Recorded call = calls.get(0);
        assertEquals("POST", call.method());
        assertEquals("application/json;charset=UTF-8", call.header("content-type"));
        assertEquals("Basic " + Base64.getEncoder().encodeToString("elastic:".getBytes(StandardCharsets.UTF_8)), call.header("authorization"));

        List<JsonNode> expectedDocs = new ArrayList<>();
        Seeds.tree(Seeds.read(Seeds.resources("classpath:PgrIndexer.json")[0])).get("PGR").forEach(doc -> {
            ((ObjectNode) doc.get("Data").get("service")).put("tenantId", tenant);
            expectedDocs.add(doc);
        });

        assertTrue(call.body().endsWith("\n"), "NDJSON ends with a newline");
        String[] lines = call.body().split("\n");
        assertEquals(2 * expectedDocs.size(), lines.length);
        for (int i = 0; i < expectedDocs.size(); i++) {
            JsonNode action = tree(lines[2 * i]);
            assertEquals("pgr-services", action.at("/index/_index").asText());
            UUID.fromString(action.at("/index/_id").asText());
            assertEquals(1, action.size());
            assertEquals(expectedDocs.get(i), tree(lines[2 * i + 1]));
        }
    }
}
