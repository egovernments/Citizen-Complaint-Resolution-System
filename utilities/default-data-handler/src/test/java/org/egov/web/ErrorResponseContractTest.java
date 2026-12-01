package org.egov.web;

import com.fasterxml.jackson.databind.JsonNode;
import org.egov.support.StubbedContextTestBase;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Status codes and error bodies. Errors are rendered by tracer's ExceptionAdvise, which maps
 * Spring MVC and Jackson 2 exception types to an {@code {"ResponseInfo":null,"Errors":[...]}}
 * body with HTTP 400. If the request converter, validator or exception types change under a
 * framework upgrade, the {@code code} / {@code id} fields below change with them.
 */
class ErrorResponseContractTest extends StubbedContextTestBase {

    private static final String JSON_TYPE = "application/json";

    private static String error(String id, String code, String message) {
        return "{\"ResponseInfo\":null,\"Errors\":[{\"id\":" + quote(id) + ",\"parentId\":null,\"code\":" + quote(code)
                + ",\"message\":" + quote(message) + ",\"description\":null,\"params\":null}]}";
    }

    private static String quote(String s) {
        return s == null ? "null" : "\"" + s + "\"";
    }

    private static void assertError(HttpResponse<String> response, String expectedBody) {
        assertEquals(400, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("content-type").orElse("").startsWith(JSON_TYPE));
        assertEquals(tree(expectedBody), tree(response.body()));
    }

    @Test
    void missingTargetTenantId_isAFieldValidationError() throws Exception {
        assertError(post("/tenant/new", JSON_TYPE, "{\"RequestInfo\":{\"apiId\":\"a\"}}"),
                error(null, "NotNull.newTenantRequest.targetTenantId", "must not be null"));
    }

    @Test
    void missingRequestInfo_isAFieldValidationError() throws Exception {
        assertError(post("/tenant/new", JSON_TYPE, "{\"targetTenantId\":\"x\"}"),
                error(null, "NotNull.newTenantRequest.requestInfo", "must not be null"));
    }

    @Test
    void setupWithoutModule_isAFieldValidationError() throws Exception {
        assertError(post("/defaultdata/setup", JSON_TYPE, "{\"RequestInfo\":{\"apiId\":\"a\"},\"targetTenantId\":\"ddhsetup\"}"),
                error(null, "NotNull.dataSetupRequest.module", "must not be null"));
    }

    @Test
    void setupWithAnEmptySchemaCodeList_violatesTheSizeRule() throws Exception {
        assertError(post("/defaultdata/setup", JSON_TYPE,
                        "{\"RequestInfo\":{\"apiId\":\"a\"},\"targetTenantId\":\"ddhsetup\",\"module\":\"PGR\",\"schemaCodes\":[]}"),
                error(null, "Size.dataSetupRequest.schemaCodes", "size must be between 1 and 128"));
    }

    /**
     * Pins a defect present before the upgrade: /defaultdata/setup reads classpath:MDMS.json,
     * which the module does not ship, so every valid request ends in IO_EXCEPTION. This pins the
     * CustomException-to-error-body path, not a desired outcome.
     */
    @Test
    void validSetupRequest_failsWithIoException_becauseMdmsJsonIsNotShipped() throws Exception {
        assertError(post("/defaultdata/setup", JSON_TYPE,
                        "{\"RequestInfo\":{\"apiId\":\"a\"},\"targetTenantId\":\"ddhsetup\",\"module\":\"PGR\"}"),
                error(null, "IO_EXCEPTION",
                        "Error reading or mapping JSON file: class path resource [MDMS.json] cannot be opened because it does not exist"));
    }

    @Test
    void truncatedJson_isReportedAsAJackson2MappingException() throws Exception {
        assertError(post("/tenant/new", JSON_TYPE, "{\"RequestInfo\": {"),
                error(null, "JsonMappingException", "Failed to deserialize certain JSON fields"));
    }

    @Test
    void wrongJsonType_isReportedAsAJackson2MappingException() throws Exception {
        assertError(post("/tenant/new", JSON_TYPE, "{\"RequestInfo\":{\"apiId\":\"a\"},\"targetTenantId\":{\"a\":1}}"),
                error(null, "JsonMappingException", "Failed to deserialize certain JSON fields"));
        assertError(post("/tenant/new", JSON_TYPE, "{\"RequestInfo\":{\"apiId\":\"a\",\"ts\":\"notanumber\"},\"targetTenantId\":\"x\"}"),
                error(null, "JsonMappingException", "Failed to deserialize certain JSON fields"));
    }

    @Test
    void invalidJsonSyntax_isReportedAsAJackson2ParseException() throws Exception {
        HttpResponse<String> response = post("/tenant/new", JSON_TYPE, "{not json}");
        assertEquals(400, response.statusCode());
        JsonNode body = tree(response.body());
        assertEquals(1, body.get("Errors").size());
        JsonNode error = body.get("Errors").get(0);
        assertEquals("JsonParseException", error.get("code").asText());
        // The rest of the message is Jackson's own wording; the code is the contract.
        assertTrue(error.get("message").asText().startsWith("Unexpected character ('n'"), error.toString());
        assertTrue(body.get("ResponseInfo").isNull());
    }

    @Test
    void emptyBody_isMissingJson() throws Exception {
        assertError(post("/tenant/new", JSON_TYPE, ""),
                error(null, "MissingJsonException", "JSON body has errors or is missing"));
    }

    @Test
    void nonJsonContentType_isUnsupportedMediaType_reportedAs400() throws Exception {
        assertError(post("/tenant/new", "text/plain", "{\"targetTenantId\":\"x\"}"),
                error("UnsupportedMediaType", "An unsupported media Type was used - text/plain", null));
    }

    @Test
    void getOnAPostEndpoint_isReportedAs400ByTheTracerAdvice() throws Exception {
        assertError(get("/tenant/new"),
                error("HttpRequestMethodNotSupportedException", "An unhandled exception occurred on the server",
                        "Request method 'GET' is not supported"));
    }

    /**
     * Changed with the Spring Boot 4 migration: the tracer advice copies the exception message, and
     * Spring 7's NoResourceFoundException message now names the request path. On Spring 6 the
     * message was "No static resource nope.". Status, id and code are unchanged.
     */
    @Test
    void unknownPath_isReportedAs400ByTheTracerAdvice() throws Exception {
        assertError(post("/nope", JSON_TYPE, "{}"),
                error("NoResourceFoundException", "An unhandled exception occurred on the server",
                        "No static resource nope for request '/default-data-handler/nope'."));
    }

    @Test
    void healthEndpoint_isUp() throws Exception {
        HttpResponse<String> response = get("/health");
        assertEquals(200, response.statusCode());
        assertEquals("UP", tree(response.body()).get("status").asText());
    }
}
