package org.egov;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.egov.support.RecordingStubServer.Recorded;
import org.egov.support.Seeds;
import org.egov.support.StubbedContextTestBase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The @Scheduled job StartupSchemaAndMasterDataInitializer fires once, 10 s after start, and
 * seeds default.tenant.id with schemas, MDMS data (default + dev), config-service data and
 * localisation (twice: the default and the dev path are the same glob). This waits for that run
 * in the shared test context and pins its calls.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StartupSchedulerFlowTest extends StubbedContextTestBase {

    private List<Recorded> localisation;

    private static Predicate<Recorded> bodyHas(String path, String jsonPointer, String value) {
        return r -> r.path().equals(path) && value.equals(tree(r).at(jsonPointer).asText());
    }

    @BeforeAll
    void awaitTheScheduledRun() throws Exception {
        int perRun = (Seeds.localisationMessages(SCHED_TENANT).size() + 99) / 100;
        localisation = STUB.await(bodyHas("/localization/messages/v1/_upsert", "/tenantId", SCHED_TENANT), 2 * perRun, Duration.ofSeconds(150));
    }

    /** The RequestInfo from classpath:requestInfo.json with {tenantid} replaced, as forwarded. */
    private static JsonNode expectedRequestInfo() {
        return tree("{\"apiId\":\"Rainmaker\",\"ver\":null,\"ts\":null,\"action\":null,\"did\":null,\"key\":null,"
                + "\"msgId\":\"1695889012604|en_IN\",\"authToken\":\"a0861b86-e221-4aef-95e2-5d9ee78827b2\",\"correlationId\":null,"
                + "\"plainAccessRequest\":{\"recordId\":null,\"plainRequestFields\":null},\"userInfo\":{\"id\":93,\"userName\":\"demo1\","
                + "\"name\":\"Jason\",\"type\":\"EMPLOYEE\",\"mobileNumber\":\"9999999997\",\"emailId\":null,\"roles\":["
                + "{\"id\":null,\"name\":\"PGR Last Mile Employee\",\"code\":\"PGR_LME\",\"tenantId\":\"" + SCHED_TENANT + "\"},"
                + "{\"id\":null,\"name\":\"Customer Support Representative\",\"code\":\"CSR\",\"tenantId\":\"" + SCHED_TENANT + "\"},"
                + "{\"id\":null,\"name\":\"Grievance Routing Officer\",\"code\":\"GRO\",\"tenantId\":\"" + SCHED_TENANT + "\"},"
                + "{\"id\":null,\"name\":\"SUPER USER\",\"code\":\"SUPERUSER\",\"tenantId\":\"" + SCHED_TENANT + "\"}],"
                + "\"tenantId\":\"" + SCHED_TENANT + "\",\"uuid\":\"9180cc27-b550-4245-96b1-e1e111e3eb3a\"}}");
    }

    @Test
    void registersEverySchemaForTheDefaultTenant() {
        Map<String, JsonNode> expected = Seeds.schemaDefinitions(SCHED_TENANT);
        List<Recorded> calls = STUB.requests(bodyHas("/mdms-v2/schema/v1/_create", "/SchemaDefinition/tenantId", SCHED_TENANT));
        assertEquals(expected.size(), calls.size());
        Map<String, JsonNode> sent = new TreeMap<>();
        for (Recorded call : calls) {
            JsonNode body = tree(call);
            assertEquals(expectedRequestInfo(), body.get("RequestInfo"));
            sent.put(body.at("/SchemaDefinition/code").asText(), body.get("SchemaDefinition"));
        }
        assertEquals(expected, sent);
    }

    @Test
    void seedsDefaultAndDevMdmsData_afterAOneRowExistenceCheckPerFile() {
        Map<String, List<JsonNode>> defaults = Seeds.mdmsRecords("classpath:mdmsData/**/*.json", SCHED_TENANT);
        Map<String, List<JsonNode>> dev = Seeds.mdmsRecords("classpath:mdmsData-dev/**/*.json", SCHED_TENANT);

        List<Recorded> searches = STUB.requests(r -> r.path().equals("/mdms-v2/v2/_search")
                && SCHED_TENANT.equals(tree(r).at("/MdmsCriteria/tenantId").asText()) && tree(r).at("/MdmsCriteria/limit").asInt() == 1);
        assertEquals(defaults.size() + dev.size(), searches.size());

        Map<String, List<String>> expected = new TreeMap<>();
        defaults.forEach((k, v) -> v.forEach(n -> expected.computeIfAbsent(k, x -> new ArrayList<>()).add(n.toString())));
        dev.forEach((k, v) -> v.forEach(n -> expected.computeIfAbsent(k, x -> new ArrayList<>()).add(n.toString())));
        Map<String, List<String>> sent = new TreeMap<>();
        for (Recorded call : STUB.requests(r -> r.path().startsWith("/mdms-v2/v2/_create/")
                && SCHED_TENANT.equals(tree(r).at("/Mdms/tenantId").asText()))) {
            JsonNode body = tree(call);
            String schemaCode = body.at("/Mdms/schemaCode").asText();
            assertEquals("/mdms-v2/v2/_create/" + schemaCode, call.path());
            assertForwardedRequestInfo_userIdRacingWithLocalisation(body.get("RequestInfo"));
            sent.computeIfAbsent(schemaCode, x -> new ArrayList<>()).add(body.at("/Mdms/data").toString());
        }
        expected.values().forEach(Collections::sort);
        sent.values().forEach(Collections::sort);
        assertEquals(expected, sent);
    }

    @Test
    void seedsConfigServiceData_atASingleSlashPath() {
        Map<String, List<JsonNode>> files = Seeds.mdmsRecords("classpath:configData/**/*.json", SCHED_TENANT);
        List<Recorded> calls = STUB.requests(r -> r.path().contains("/config-service/config/v1/_create/")
                && SCHED_TENANT.equals(tree(r).at("/configData/tenantId").asText()));
        assertEquals(files.values().stream().mapToInt(List::size).sum(), calls.size());
        Set<String> codes = new HashSet<>();
        for (Recorded call : calls) {
            // The configured URI is host + "/" + "/config-service/...": RestTemplate collapses the "//".
            assertTrue(call.path().startsWith("/config-service/config/v1/_create/"), call.path());
            String code = call.path().substring("/config-service/config/v1/_create/".length());
            codes.add(code);
            JsonNode body = tree(call);
            assertEquals(Set.of("configData", "RequestInfo"), names(body));
            assertEquals(Set.of("tenantId", "data", "isActive"), names(body.get("configData")));
            assertTrue(files.get(code).contains(body.at("/configData/data")), "config data sent as shipped");
            assertEquals(expectedRequestInfo(), body.get("RequestInfo"));
        }
        assertEquals(files.keySet(), codes);
    }

    @Test
    void upsertsLocalisationTwice_onceForTheDefaultAndOnceForTheDevPath() {
        int messages = Seeds.localisationMessages(SCHED_TENANT).size();
        assertEquals(2 * ((messages + 99) / 100), localisation.size());
        int total = 0;
        ObjectNode requestInfo = (ObjectNode) expectedRequestInfo();
        ((ObjectNode) requestInfo.get("userInfo")).put("id", 128);
        for (Recorded call : localisation) {
            JsonNode body = tree(call);
            assertEquals(requestInfo, body.get("RequestInfo"));
            total += body.get("messages").size();
        }
        assertEquals(2 * messages, total);
    }

    @Test
    void doesNotCreateUsersEmployeesOrBoundaries_inTheFirstFourMinutes() {
        assertTrue(STUB.requests(r -> r.path().contains("/boundary-service/")).isEmpty());
        assertTrue(STUB.requests(r -> r.path().equals("/egov-hrms/employees/_create") && r.body().contains(SCHED_TENANT)).isEmpty());
        assertTrue(STUB.requests(r -> r.path().equals("/user/users/_createnovalidate") && r.body().contains("\"" + SCHED_TENANT + "\"")
                && !r.body().contains("ddhkafka")).isEmpty());
    }

    /**
     * LocalizationUtil.upsertLocalizationFromFile runs @Async and sets userInfo.id = 128 on the
     * caller's own RequestInfo object, while the scheduler thread goes on to post the dev MDMS
     * data with that same object. So those rows carry id 93 or 128 depending on timing (behaviour
     * of the unmodified service). Everything else in the RequestInfo is deterministic.
     */
    private static void assertForwardedRequestInfo_userIdRacingWithLocalisation(JsonNode actual) {
        long id = actual.at("/userInfo/id").asLong();
        assertTrue(id == 93 || id == 128, "userInfo.id " + id);
        ObjectNode copy = actual.deepCopy();
        ((ObjectNode) copy.get("userInfo")).put("id", 93);
        assertEquals(expectedRequestInfo(), copy);
    }

    private static Set<String> names(JsonNode node) {
        Set<String> names = new HashSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
