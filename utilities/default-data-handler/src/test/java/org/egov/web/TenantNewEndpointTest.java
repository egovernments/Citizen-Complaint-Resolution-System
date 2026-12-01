package org.egov.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.egov.support.RecordingStubServer.Recorded;
import org.egov.support.Seeds;
import org.egov.support.StubbedContextTestBase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * POST /default-data-handler/tenant/new, end to end through the real web stack and the tracer
 * RestTemplate, against recording stubs. Pins the response body and every outbound call the
 * service makes for the new tenant: URL, JSON body (including the RequestInfo it forwards and its
 * nulls) and the correlation header.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TenantNewEndpointTest extends StubbedContextTestBase {

    private static final String TENANT = "ddhnew";
    private static final String CORRELATION_ID = "corr-tenant-new-1";

    private static final String REQUEST = "{\"RequestInfo\":{\"apiId\":\"Rainmaker\",\"ver\":\"1.0\",\"ts\":1700000000000,"
            + "\"authToken\":\"tok-1\",\"msgId\":\"m-1|en_IN\",\"userInfo\":{\"id\":7,\"uuid\":\"uuid-7\",\"userName\":\"admin\","
            + "\"tenantId\":\"other\",\"type\":\"EMPLOYEE\",\"roles\":[{\"code\":\"SUPERUSER\",\"name\":\"Super\",\"tenantId\":\"other\"}]},"
            + "\"unknownInRequestInfo\":\"ignored\"},"
            + "\"targetTenantId\":\"" + TENANT + "\",\"unknownTopLevel\":{\"x\":1}}";

    /**
     * The RequestInfo every synchronous call forwards: the caller's, serialised with all its
     * null fields, with userInfo.tenantId switched to the target tenant.
     */
    private static final String FORWARDED_REQUEST_INFO = "{\"apiId\":\"Rainmaker\",\"ver\":\"1.0\",\"ts\":1700000000000,\"action\":null,"
            + "\"did\":null,\"key\":null,\"msgId\":\"m-1|en_IN\",\"authToken\":\"tok-1\",\"correlationId\":null,\"plainAccessRequest\":null,"
            + "\"userInfo\":{\"id\":7,\"userName\":\"admin\",\"name\":null,\"type\":\"EMPLOYEE\",\"mobileNumber\":null,\"emailId\":null,"
            + "\"roles\":[{\"id\":null,\"name\":\"Super\",\"code\":\"SUPERUSER\",\"tenantId\":\"other\"}],\"tenantId\":\"" + TENANT + "\",\"uuid\":\"uuid-7\"}}";

    private HttpResponse<String> response;
    private final Map<Recorded, JsonNode> parsed = Collections.synchronizedMap(new IdentityHashMap<>());

    @BeforeAll
    void createTheTenant() throws Exception {
        response = post("/tenant/new", "application/json", REQUEST, "x-correlation-id", CORRELATION_ID);
        // Localisation is @Async and finishes after the 202; wait for every batch.
        int batches = (Seeds.localisationMessages(TENANT).size() + 99) / 100;
        STUB.await(localisation(), batches, Duration.ofSeconds(120));
    }

    private JsonNode body(Recorded r) {
        return parsed.computeIfAbsent(r, StubbedContextTestBase::tree);
    }

    private Predicate<Recorded> schemaCreate() {
        return r -> r.path().equals("/mdms-v2/schema/v1/_create") && TENANT.equals(body(r).path("SchemaDefinition").path("tenantId").asText());
    }

    private Predicate<Recorded> mdmsSearch() {
        return r -> r.path().equals("/mdms-v2/v2/_search") && TENANT.equals(body(r).path("MdmsCriteria").path("tenantId").asText());
    }

    private Predicate<Recorded> mdmsCreate() {
        return r -> r.path().startsWith("/mdms-v2/v2/_create/") && TENANT.equals(body(r).path("Mdms").path("tenantId").asText());
    }

    private Predicate<Recorded> userCreate() {
        return r -> r.path().equals("/user/users/_createnovalidate") && TENANT.equals(body(r).path("user").path("tenantId").asText());
    }

    private Predicate<Recorded> employeeCreate() {
        // HRMS.json also ships a city-level employee ({tenantid}.citya), so match on the forwarded RequestInfo.
        return r -> r.path().equals("/egov-hrms/employees/_create") && TENANT.equals(body(r).path("RequestInfo").path("userInfo").path("tenantId").asText());
    }

    private Predicate<Recorded> passwordReset() {
        return r -> r.path().equals("/user/users/_updatenovalidate") && TENANT.equals(body(r).path("requestInfo").path("userInfo").path("tenantId").asText());
    }

    private Predicate<Recorded> localisation() {
        return r -> r.path().equals("/localization/messages/v1/_upsert") && TENANT.equals(body(r).path("tenantId").asText());
    }

    /** The request also carries unknown fields at the top level and inside RequestInfo: they are ignored. */
    @Test
    void respondsAccepted_withTheRequestInfoEchoedAsResponseInfo() {
        assertEquals(202, response.statusCode());
        assertTrue(response.headers().firstValue("content-type").orElse("").startsWith("application/json"),
                "content-type " + response.headers().firstValue("content-type"));
        assertEquals(tree("{\"ResponseInfo\":{\"apiId\":\"Rainmaker\",\"ver\":\"1.0\",\"ts\":1700000000000,\"resMsgId\":\"uief87324\","
                        + "\"msgId\":\"m-1|en_IN\",\"status\":\"successful\"},\"targetTenantId\":\"" + TENANT + "\",\"module\":null,"
                        + "\"schemaCodes\":null,\"onlySchemas\":null}"),
                tree(response.body()));
    }

    @Test
    void registersEveryShippedSchemaDefinitionOnce_forTheTargetTenant() {
        Map<String, JsonNode> expected = Seeds.schemaDefinitions(TENANT);
        List<Recorded> calls = STUB.requests(schemaCreate());
        assertEquals(expected.size(), calls.size(), "one schema/v1/_create per SchemaDefinition");

        Map<String, JsonNode> sent = new TreeMap<>();
        for (Recorded call : calls) {
            JsonNode body = body(call);
            assertEquals(Set.of("RequestInfo", "SchemaDefinition"), fieldNames(body));
            assertEquals(tree(FORWARDED_REQUEST_INFO), body.get("RequestInfo"));
            sent.put(body.get("SchemaDefinition").get("code").asText(), body.get("SchemaDefinition"));
        }
        assertEquals(expected, sent, "the SchemaDefinition is forwarded exactly as shipped");
    }

    @Test
    void checksEachMdmsDataFileForExistingRows_withALimitOneSearch() {
        Map<String, List<JsonNode>> files = Seeds.mdmsRecords("classpath:mdmsData/**/*.json", TENANT);
        List<Recorded> calls = STUB.requests(mdmsSearch());
        assertEquals(files.size(), calls.size(), "one idempotency search per data file");

        Set<String> searched = new HashSet<>();
        for (Recorded call : calls) {
            JsonNode body = body(call);
            assertEquals(Set.of("RequestInfo", "MdmsCriteria"), fieldNames(body));
            assertEquals(tree(FORWARDED_REQUEST_INFO), body.get("RequestInfo"));
            String schemaCode = body.get("MdmsCriteria").get("schemaCode").asText();
            searched.add(schemaCode);
            assertEquals(tree("{\"tenantId\":\"" + TENANT + "\",\"ids\":null,\"uniqueIdentifiers\":null,\"schemaCode\":\"" + schemaCode
                    + "\",\"filters\":null,\"isActive\":null,\"offset\":0,\"limit\":1}"), body.get("MdmsCriteria"));
        }
        assertEquals(files.keySet(), searched);
    }

    @Test
    void createsEveryMdmsRecord_atItsSchemaCodePath() {
        Map<String, List<JsonNode>> files = Seeds.mdmsRecords("classpath:mdmsData/**/*.json", TENANT);
        Map<String, List<String>> sent = new TreeMap<>();
        for (Recorded call : STUB.requests(mdmsCreate())) {
            JsonNode body = body(call);
            assertEquals(Set.of("Mdms", "RequestInfo"), fieldNames(body));
            assertEquals(tree(FORWARDED_REQUEST_INFO), body.get("RequestInfo"));
            JsonNode mdms = body.get("Mdms");
            assertEquals(Set.of("tenantId", "schemaCode", "data", "isActive"), fieldNames(mdms));
            assertTrue(mdms.get("isActive").booleanValue());
            String schemaCode = mdms.get("schemaCode").asText();
            assertEquals("/mdms-v2/v2/_create/" + schemaCode, call.path(), "path carries the schema code");
            sent.computeIfAbsent(schemaCode, k -> new ArrayList<>()).add(mdms.get("data").toString());
        }
        Map<String, List<String>> expected = new TreeMap<>();
        files.forEach((code, records) -> expected.put(code, records.stream().map(JsonNode::toString).sorted().collect(Collectors.toList())));
        sent.values().forEach(Collections::sort);
        assertEquals(expected, sent, "every seed record is sent once, unchanged apart from {tenantid}");
    }

    @Test
    void createsUsersFromUserJson_underALowerCaseRequestInfoKey() {
        List<JsonNode> users = Seeds.array("classpath:User.json", TENANT);
        List<Recorded> calls = STUB.requests(userCreate());
        assertEquals(users.size(), calls.size());
        for (int i = 0; i < calls.size(); i++) {
            JsonNode body = body(calls.get(i));
            assertEquals(Set.of("requestInfo", "user"), fieldNames(body));
            assertEquals(tree(FORWARDED_REQUEST_INFO), body.get("requestInfo"));
            assertTrue(users.contains(body.get("user")), "user sent as shipped: " + body.get("user"));
        }
    }

    @Test
    void createsEmployeesFromHrmsJson_thenSetsEachEmployeesPassword() {
        List<JsonNode> employees = Seeds.array("classpath:HRMS.json", TENANT);
        List<Recorded> creates = STUB.requests(employeeCreate());
        assertEquals(employees.size(), creates.size());
        for (Recorded call : creates) {
            JsonNode body = body(call);
            assertEquals(Set.of("Employees", "RequestInfo"), fieldNames(body));
            assertEquals(tree(FORWARDED_REQUEST_INFO), body.get("RequestInfo"));
            assertEquals(1, body.get("Employees").size());
            assertTrue(employees.contains(body.get("Employees").get(0)), "employee sent as shipped");
        }

        List<Recorded> resets = STUB.requests(passwordReset());
        assertEquals(employees.size(), resets.size(), "one password update per created employee");
        // The stub's HRMS response user, with the default password added.
        JsonNode expectedUser = tree("{\"userName\":\"EMP-USER\",\"name\":\"Stub Employee\",\"tenantId\":\"stub\",\"roles\":[],\"password\":\"eGov@123\"}");
        for (Recorded call : resets) {
            JsonNode body = body(call);
            assertEquals(Set.of("user", "requestInfo"), fieldNames(body));
            assertEquals(expectedUser, body.get("user"));
            assertEquals(tree(FORWARDED_REQUEST_INFO), body.get("requestInfo"));
        }
    }

    @Test
    void upsertsEveryLocalisationMessage_inBatchesOfAtMost100() {
        List<JsonNode> shipped = Seeds.localisationMessages(TENANT);
        List<Recorded> calls = STUB.requests(localisation());
        assertEquals((shipped.size() + 99) / 100, calls.size(), "batches of 100");

        ObjectNode requestInfo = (ObjectNode) tree(FORWARDED_REQUEST_INFO);
        ((ObjectNode) requestInfo.get("userInfo")).put("id", 128);  // LocalizationUtil overwrites the user id
        List<String> sent = new ArrayList<>();
        for (Recorded call : calls) {
            JsonNode body = body(call);
            assertEquals(Set.of("RequestInfo", "tenantId", "messages"), fieldNames(body));
            assertEquals(requestInfo, body.get("RequestInfo"));
            assertTrue(body.get("messages").size() <= 100);
            body.get("messages").forEach(m -> {
                assertEquals(Set.of("code", "message", "module", "locale"), fieldNames(m));
                sent.add(m.toString());
            });
        }
        List<String> expected = new ArrayList<>();
        for (JsonNode m : shipped) {
            ObjectNode normalised = JSON.createObjectNode();
            for (String field : List.of("code", "message", "module", "locale")) {
                normalised.set(field, m.has(field) ? m.get(field) : null);
            }
            expected.add(normalised.toString());
        }
        Collections.sort(sent);
        Collections.sort(expected);
        assertEquals(expected, sent, "every shipped message is upserted once; dynamic labels carry the upper-cased tenant");
        assertTrue(sent.stream().anyMatch(s -> s.contains(TENANT.toUpperCase())), "dynamic-labels.json was tenant-substituted");
    }

    @Test
    void forwardsTheCallersCorrelationId_onEverySynchronousCall_andNoneOnTheAsyncLocalisation() {
        List<Recorded> synchronous = new ArrayList<>();
        synchronous.addAll(STUB.requests(schemaCreate()));
        synchronous.addAll(STUB.requests(mdmsSearch()));
        synchronous.addAll(STUB.requests(mdmsCreate()));
        synchronous.addAll(STUB.requests(userCreate()));
        synchronous.addAll(STUB.requests(employeeCreate()));
        synchronous.addAll(STUB.requests(passwordReset()));
        assertTrue(synchronous.size() > 0);
        for (Recorded call : synchronous) {
            assertEquals(CORRELATION_ID, call.header("x-correlation-id"), call.path());
            assertEquals("POST", call.method());
            assertTrue(call.header("content-type").startsWith("application/json"), call.path());
        }
        for (Recorded call : STUB.requests(localisation())) {
            String correlation = call.header("x-correlation-id");
            assertTrue(correlation == null || correlation.isEmpty(), "async batch carries no correlation id: " + correlation);
        }
    }

    @Test
    void callsNothingElse_forTheNewTenant() {
        int accounted = 0;
        for (Predicate<Recorded> p : List.of(schemaCreate(), mdmsSearch(), mdmsCreate(), userCreate(), employeeCreate(), passwordReset(), localisation())) {
            accounted += STUB.requests(p).size();
        }
        List<Recorded> mentioningTenant = STUB.requests(r -> r.body().contains("\"" + TENANT + "\""));
        assertEquals(accounted, mentioningTenant.size(),
                "unexpected calls: " + mentioningTenant.stream().map(Recorded::path).collect(Collectors.toCollection(TreeSet::new)));
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new HashSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
