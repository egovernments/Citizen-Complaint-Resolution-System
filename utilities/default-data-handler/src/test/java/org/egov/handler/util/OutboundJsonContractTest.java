package org.egov.handler.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.egov.common.contract.request.RequestInfo;
import org.egov.handler.repository.ServiceRequestRepository;
import org.egov.handler.web.models.Mdms;
import org.egov.handler.web.models.MdmsRequest;
import org.egov.handler.web.models.MdmsResponseV2;
import org.egov.handler.web.models.Role;
import org.egov.support.RecordingStubServer.Recorded;
import org.egov.support.StubbedContextTestBase;
import org.egov.tracer.model.CustomException;
import org.egov.tracer.model.ServiceCallException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestTemplate;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The tracer-provided RestTemplate is the only HTTP client the service uses. These tests pin how
 * it writes Jackson 2 trees and POJOs, how it reads responses back into Jackson 2 types, and how
 * HTTP error statuses surface to the service's own code.
 */
class OutboundJsonContractTest extends StubbedContextTestBase {

    @Autowired
    private RestTemplate restTemplate;

    @Autowired
    private MdmsV2Util mdmsV2Util;

    @Autowired
    private ServiceRequestRepository serviceRequestRepository;

    @AfterEach
    void clearOverrides() {
        STUB.clearOverrides();
    }

    private Recorded lastCallWith(String marker) {
        List<Recorded> calls = STUB.requests(r -> r.body().contains(marker));
        assertEquals(1, calls.size(), "exactly one call carries " + marker);
        return calls.get(0);
    }

    @Test
    void writesAJackson2ObjectNodeBody_asItsTree() {
        ObjectNode node = JSON.createObjectNode();
        node.put("marker", "tree-body").put("int", 1).put("long", 1700000000000L).put("dbl", 1.5).putNull("nil");
        node.putObject("nested").putArray("list").add("a").add(2).addNull();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        restTemplate.postForObject(STUB.baseUrl() + "/echo", new HttpEntity<>(node, headers), Object.class);

        Recorded call = lastCallWith("tree-body");
        assertEquals(node, tree(call));
        assertEquals("application/json", call.header("content-type"));
        assertEquals("application/json, application/*+json", call.header("accept"));
        // The body is buffered and sent with a Content-Length, never chunked.
        assertEquals(String.valueOf(call.body().getBytes(java.nio.charset.StandardCharsets.UTF_8).length), call.header("content-length"));
        assertNull(call.header("transfer-encoding"));
    }

    @Test
    void writesAPojoMap_withNullsKept_andLocalDateAsAnArray() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("RequestInfo", RequestInfo.builder().apiId("pojo-body").msgId("m").ts(5L).build());
        payload.put("Role", Role.builder().code("C").createdDate(LocalDate.of(2024, 1, 31)).build());
        restTemplate.postForObject(STUB.baseUrl() + "/echo", payload, Object.class);

        // RestTemplate builds its own Jackson 2 mapper (not the Boot bean), which writes dates as timestamps.
        assertEquals(tree("{\"Role\":{\"id\":null,\"name\":null,\"code\":\"C\",\"description\":null,\"createdBy\":null,"
                        + "\"createdDate\":[2024,1,31],\"lastModifiedBy\":null,\"lastModifiedDate\":null,\"tenantId\":null},"
                        + "\"RequestInfo\":{\"apiId\":\"pojo-body\",\"ver\":null,\"ts\":5,\"action\":null,\"did\":null,\"key\":null,"
                        + "\"msgId\":\"m\",\"authToken\":null,\"correlationId\":null,\"plainAccessRequest\":null,\"userInfo\":null}}"),
                tree(lastCallWith("pojo-body")));
    }

    @Test
    void readsAResponseIntoJackson2Types_ignoringUnknownFields() {
        MdmsResponseV2 response = restTemplate.postForObject(STUB.baseUrl() + "/echo", Map.of("marker", "read-typed"), MdmsResponseV2.class);
        assertEquals("ok", response.getResponseInfo().getStatus());
        assertEquals(1, response.getMdms().size());
        Mdms row = response.getMdms().get(0);
        assertEquals("a.b", row.getSchemaCode());
        assertEquals("u", row.getUniqueIdentifier());
        assertInstanceOf(ObjectNode.class, row.getData(), "data is a Jackson 2 tree");
        assertEquals(tree("{\"code\":\"X\",\"nested\":{\"n\":[1,2,3]},\"nil\":null}"), row.getData());

        Object untyped = restTemplate.postForObject(STUB.baseUrl() + "/echo", Map.of("marker", "read-map"), Map.class);
        assertInstanceOf(LinkedHashMap.class, untyped, "UserUtil and OtpUtil cast Map responses to LinkedHashMap");
    }

    /**
     * Pins a defect present before the upgrade: the configured mdms data create URI is a URL
     * template ending in {schemaCode}; MdmsV2Util appends "/" + schemaCode without expanding it,
     * and RestTemplate rejects the unexpanded variable before any request is sent. Every caller
     * (TenantBoundary copy, PGR notification rows, /defaultdata/setup role-actions) therefore never
     * reaches mdms-v2.
     */
    @Test
    void mdmsV2UtilCreateMdmsData_neverSendsBecauseOfTheUnexpandedSchemaCodeVariable() {
        int before = STUB.requests().size();
        CustomException thrown = assertThrows(CustomException.class, () -> mdmsV2Util.createMdmsData(MdmsRequest.builder()
                .requestInfo(RequestInfo.builder().apiId("a").build())
                .mdms(Mdms.builder().tenantId("ddhtemplate").schemaCode("a.b").data(JSON.createObjectNode().put("k", "v")).build())
                .build()));
        assertEquals("MDMS_DATA_CREATE_FAILED", thrown.getCode());
        assertTrue(thrown.getMessage().contains("schemaCode"), thrown.getMessage());
        assertTrue(STUB.requests(r -> r.body().contains("ddhtemplate")).isEmpty());
        assertTrue(STUB.requests().size() >= before);
    }

    @Test
    void a4xxFromAServiceBecomesAServiceCallException_carryingTheResponseBody() {
        String errorBody = "{\"Errors\":[{\"code\":\"INVALID\",\"message\":\"bad\"}]}";
        STUB.override(r -> r.body().contains("status-400"), 400, errorBody);
        ServiceCallException thrown = assertThrows(ServiceCallException.class, () -> serviceRequestRepository.fetchResult(
                new StringBuilder(STUB.baseUrl() + "/user-otp/v1/_send"), Map.of("marker", "status-400")));
        assertEquals(tree(errorBody), tree(thrown.getError()));
    }

    @Test
    void a5xxFromAServiceIsLoggedAndYieldsNull() {
        STUB.override(r -> r.body().contains("status-500"), 500, "{\"Errors\":[{\"code\":\"BOOM\"}]}");
        assertNull(serviceRequestRepository.fetchResult(new StringBuilder(STUB.baseUrl() + "/user-otp/v1/_send"), Map.of("marker", "status-500")));
        assertEquals(1, STUB.requests(r -> r.body().contains("status-500")).size());
    }

    @Test
    void a2xxMapResponseIsReturnedAsIs() {
        Object result = serviceRequestRepository.fetchResult(new StringBuilder(STUB.baseUrl() + "/user-otp/v1/_send"), Map.of("marker", "status-200"));
        assertEquals(Map.of("isSuccessful", true), result);
        JsonNode sent = tree(lastCallWith("status-200"));
        assertEquals(tree("{\"marker\":\"status-200\"}"), sent);
    }
}
