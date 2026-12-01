package org.egov.pgr.upgrade;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.egov.pgr.PGRApp;
import org.egov.pgr.web.models.ServiceRequest;
import org.egov.pgr.web.models.Status;
import org.egov.pgr.web.models.boundary.BoundaryResponse;
import org.egov.tracer.kafka.deserializer.HashMapDeserializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.skyscreamer.jsonassert.JSONAssert;
import org.skyscreamer.jsonassert.JSONCompareMode;
import org.springframework.kafka.support.serializer.JsonSerializer;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.egov.pgr.upgrade.ApplicationContextUpgradeTest.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the JSON contracts that ride on Jackson and spring-kafka: how pgr's own ObjectMapper reads
 * and writes the complaint payload, what the producer's JsonSerializer puts on save-pgr-request,
 * and how tracer's HashMapDeserializer hands a record back to the consumers. A Jackson or
 * spring-kafka upgrade that changes a field name, null handling, number form or the type header
 * fails here. No Spring context: the mapper is built by {@link PGRApp#objectMapper()} itself.
 */
class JsonAndKafkaContractTest {

    private static ObjectMapper mapper;

    @BeforeAll
    static void appMapper() {
        PGRApp app = new PGRApp();
        ReflectionTestUtils.setField(app, "timeZone", "UTC");
        mapper = app.objectMapper();
    }

    private static ServiceRequest incoming() throws Exception {
        return mapper.readValue(resource("upgrade/service-request-in.json"), ServiceRequest.class);
    }

    @Test
    void readsMixedCaseKeysUnknownFieldsNestedObjectsAndNumbers() throws Exception {
        ServiceRequest request = incoming();
        assertEquals("pg.citya", request.getService().getTenantId());
        assertEquals("StreetLightNotWorking", request.getService().getServiceCode());
        assertEquals(Integer.valueOf(4), request.getService().getRating());
        assertFalse(request.getService().isActive());
        assertEquals(12.5, request.getService().getAddress().getGeoLocation().getLatitude());
        assertEquals(77.123456789, request.getService().getAddress().getGeoLocation().getLongitude());
        assertEquals(1764560000000L, request.getService().getAuditDetails().getCreatedTime());
        assertEquals("LOC1", request.getService().getAddress().getLocality().getCode());
        assertEquals(List.of("emp-1", "emp-2"), request.getWorkflow().getAssignes());
        assertEquals("emp-1", request.getRequestInfo().getUserInfo().getUuid());
        assertEquals("PENDINGFORASSIGNMENT", request.getService().getProcessInstance().getState().getApplicationStatus());
        @SuppressWarnings("unchecked")
        Map<String, Object> additional = (Map<String, Object>) request.getService().getAdditionalDetail();
        assertEquals(Map.of("a", 1, "b", List.of("x", "y")), additional.get("nested"));
        assertTrue(additional.containsKey("nullValue") && additional.get("nullValue") == null);
    }

    @Test
    void writesTheComplaintPayloadUnchanged() throws Exception {
        String written = mapper.writeValueAsString(incoming());
        ApplicationContextUpgradeTest.dump("service-request-out", written);
        JSONAssert.assertEquals(resource("upgrade/service-request-out.json"), written, JSONCompareMode.STRICT);
    }

    @Test
    void enumAndJsonNodeFieldsRoundTrip() throws Exception {
        assertEquals("\"ACTIVE\"", mapper.writeValueAsString(Status.ACTIVE));
        assertEquals(Status.INACTIVE, mapper.readValue("\"INACTIVE\"", Status.class));

        BoundaryResponse boundaries = mapper.readValue("{\"ResponseInfo\":null,\"Boundary\":[{\"code\":\"LOC1\","
                + "\"geometry\":{\"type\":\"Point\",\"coordinates\":[77.25,12.5]},\"additionalDetails\":null,"
                + "\"unknown\":true}],\"TotalCount\":1}", BoundaryResponse.class);
        JsonNode geometry = boundaries.getBoundary().get(0).getGeometry();
        assertEquals(77.25, geometry.path("coordinates").get(0).asDouble());
        assertTrue(boundaries.getBoundary().get(0).getAdditionalDetails() == null
                || boundaries.getBoundary().get(0).getAdditionalDetails().isNull());
    }

    @Test
    void wrongTypeIsAJacksonMappingException() {
        // tracer's ExceptionAdvise maps com.fasterxml JsonMappingException to the "JsonMappingException" error code
        assertThrows(com.fasterxml.jackson.databind.JsonMappingException.class,
                () -> mapper.readValue("{\"RequestInfo\":{\"ts\":\"not-a-number\"}}", ServiceRequest.class));
    }

    @Test
    void producerJsonSerializerWritesTheRecordTheConsumersExpect() throws Exception {
        ServiceRequest request = incoming();
        RecordHeaders headers = new RecordHeaders();
        byte[] bytes;
        try (JsonSerializer<Object> serializer = new JsonSerializer<>()) {
            serializer.configure(new HashMap<>(), false);
            bytes = serializer.serialize("save-pgr-request", headers, request);
        }
        Header type = headers.lastHeader("__TypeId__");
        assertNotNull(type, "JsonSerializer no longer adds the __TypeId__ header");
        assertEquals(ServiceRequest.class.getName(), new String(type.value(), StandardCharsets.UTF_8));
        ApplicationContextUpgradeTest.dump("kafka-save-pgr-request", new String(bytes, StandardCharsets.UTF_8));
        JSONAssert.assertEquals(resource("upgrade/kafka-save-pgr-request.json"),
                new String(bytes, StandardCharsets.UTF_8), JSONCompareMode.STRICT);

        // the notification consumer: tracer HashMapDeserializer, then pgr's mapper
        HashMap<String, Object> record;
        try (HashMapDeserializer deserializer = new HashMapDeserializer()) {
            deserializer.configure(Map.of("spring.json.use.type.headers", false), false);
            record = deserializer.deserialize("save-pgr-request", headers, bytes);
        }
        ServiceRequest back = mapper.convertValue(record, ServiceRequest.class);
        JSONAssert.assertEquals(mapper.writeValueAsString(request), mapper.writeValueAsString(back), JSONCompareMode.STRICT);
    }

    @Test
    void consumerReadsAnHrmsEventWithoutTypeHeaders() {
        byte[] event = ("{\"Employees\":[{\"uuid\":\"e-1\",\"tenantId\":\"pg.citya\",\"isActive\":true,"
                + "\"assignments\":[{\"department\":\"D1\",\"isCurrentAssignment\":true,\"reportingTo\":\"b-1\","
                + "\"fromDate\":1700000000000}],\"unknown\":{\"x\":null}}]}").getBytes(StandardCharsets.UTF_8);
        HashMap<String, Object> record;
        try (HashMapDeserializer deserializer = new HashMapDeserializer()) {
            deserializer.configure(Map.of("spring.json.use.type.headers", false), false);
            record = deserializer.deserialize("save-hrms-employee", new RecordHeaders(), event);
        }
        JsonNode employee = mapper.valueToTree(record).path("Employees").path(0);
        assertEquals("b-1", employee.path("assignments").path(0).path("reportingTo").asText());
        assertEquals(1700000000000L, employee.path("assignments").path(0).path("fromDate").asLong());
        assertTrue(employee.path("unknown").has("x"));
        assertNull(record.get("missing"));
    }
}
