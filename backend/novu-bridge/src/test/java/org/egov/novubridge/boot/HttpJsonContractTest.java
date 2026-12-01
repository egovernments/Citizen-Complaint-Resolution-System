package org.egov.novubridge.boot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The HTTP contract as a client sees it, over a real socket through the embedded server, the
 * filters, Spring MVC, Jackson and tracer's {@code ExceptionAdvise}: status codes, content types,
 * response bodies (nulls included, key order included) and error-body shapes. Expected bodies live
 * under {@code src/test/resources/boot/}.
 */
class HttpJsonContractTest extends BootContextTestSupport {

    private static final String JSON_TYPE = "application/json";

    @Test
    void validate_answersTheDryRunResponse_withNullsAndFieldOrderAsBefore() throws Exception {
        Reply r = post(BASE + "/dispatch/_validate", JSON_TYPE, resource("/boot/validate-request.json"));
        assertEquals(200, r.status(), r.toString());
        assertTrue(r.contentType().startsWith(JSON_TYPE), r.toString());

        JsonNode body = r.json();
        JsonNode ts = body.path("responseInfo").path("ts");
        assertTrue(ts.isIntegralNumber() && Math.abs(ts.asLong() - System.currentTimeMillis()) < 600_000,
                "responseInfo.ts is epoch millis: " + ts);
        ((ObjectNode) body.get("responseInfo")).put("ts", 0);
        assertEquals(JSON.readTree(resource("/boot/validate-response.json")), body, r.body());

        assertEquals(List.of("responseInfo", "result"), fieldOrder(body));
        assertEquals(List.of("apiId", "ver", "ts", "resMsgId", "msgId", "status"), fieldOrder(body.get("responseInfo")));
        assertEquals(List.of("valid", "preferenceAllowed", "derivedContext", "novuTriggered", "novuStatusCode",
                "novuResponse", "diagnostics"), fieldOrder(body.get("result")));
        assertEquals(List.of("channel", "audience", "workflowState", "locale", "recipientMobile", "recipientUserId",
                        "subscriberId", "renderedBody", "renderedSubject", "email", "name", "transactionId", "sourcePath"),
                fieldOrder(body.get("result").get("derivedContext")));
    }

    /** A CustomException from the pipeline becomes tracer's error body with HTTP 400. */
    @Test
    void validate_refusedEnvelope_isTracersErrorBody() throws Exception {
        String request = resource("/boot/validate-request.json").replace("\"eventId\": \"3f1c9c4e-1f0a-4a1c-9c55-2b3d6f1f0a11\",", "");
        Reply r = post(BASE + "/dispatch/_validate", JSON_TYPE, request);
        assertEquals(400, r.status(), r.toString());
        assertTrue(r.contentType().startsWith(JSON_TYPE), r.toString());
        assertEquals(JSON.readTree("{\"ResponseInfo\":null,\"Errors\":[{\"id\":null,\"parentId\":null,"
                + "\"code\":\"NB_INVALID_EVENT\",\"message\":\"eventId is required\",\"description\":null,"
                + "\"params\":null}]}"), r.json(), r.body());
    }

    /**
     * {@code @Valid @NotNull} on the request is not enforced: no Bean Validation provider is on the
     * classpath, so a null event reaches the pipeline, whose first log line dereferences it before
     * the validator's own null check. tracer answers the NullPointerException with 400. (Pinned as
     * found; not fixed here.)
     */
    @Test
    void validate_nullEvent_reachesThePipeline_beanValidationIsNotEnforced() throws Exception {
        Reply r = post(BASE + "/dispatch/_validate", JSON_TYPE, "{\"RequestInfo\":{\"apiId\":\"nb-test\"},\"event\":null}");
        assertEquals(400, r.status(), r.toString());
        assertEquals(JSON.readTree(resource("/boot/error-null-event.json")), r.json(), r.body());
    }

    @Test
    void validate_malformedJson_isTracersJsonParseErrorBody() throws Exception {
        Reply r = post(BASE + "/dispatch/_validate", JSON_TYPE, "{\"RequestInfo\": {\"apiId\": \"nb-test\"}, \"event\": {");
        assertEquals(400, r.status(), r.toString());
        assertEquals(JSON.readTree(resource("/boot/error-malformed-json.json")), r.json(), r.body());
    }

    @Test
    void validate_wrongValueType_isTracersJsonMappingErrorBody() throws Exception {
        Reply r = post(BASE + "/dispatch/_validate", JSON_TYPE,
                "{\"RequestInfo\":{\"apiId\":\"nb-test\"},\"send\":{\"not\":\"a boolean\"},\"event\":{}}");
        assertEquals(400, r.status(), r.toString());
        assertEquals(JSON.readTree(resource("/boot/error-wrong-type.json")), r.json(), r.body());
    }

    @Test
    void validate_unsupportedMediaType_isTracersErrorBody() throws Exception {
        Reply r = post(BASE + "/dispatch/_validate", "text/plain", "hello");
        assertEquals(400, r.status(), "tracer answers 400, not 415: " + r);
        assertEquals(JSON.readTree(resource("/boot/error-unsupported-media-type.json")), r.json(), r.body());
    }

    @Test
    void validate_wrongMethod_andAnUnknownPath_areTracerErrorBodies() throws Exception {
        Reply wrongMethod = get(BASE + "/dispatch/_validate");
        assertEquals(400, wrongMethod.status(), "tracer answers 400, not 405: " + wrongMethod);
        assertEquals(JSON.readTree(resource("/boot/error-method-not-allowed.json")), wrongMethod.json(), wrongMethod.body());

        Reply unknown = get(BASE + "/no-such-endpoint");
        assertEquals(400, unknown.status(), "tracer answers 400, not 404: " + unknown);
        assertEquals(JSON.readTree(resource("/boot/error-not-found.json")), unknown.json(), unknown.body());
    }

    @Test
    void contract_isServedWithItsMediaTypes() throws Exception {
        Reply envelope = get(BASE + "/contract/envelope");
        assertEquals(200, envelope.status(), envelope.toString());
        assertTrue(envelope.contentType().startsWith(JSON_TYPE), envelope.toString());
        assertEquals(JSON.readTree(resource("/contract/envelope-v1.schema.json")), envelope.json());

        Reply openapi = get(BASE + "/contract/openapi");
        assertEquals(200, openapi.status(), openapi.toString());
        assertTrue(openapi.contentType().startsWith("application/yaml"), openapi.toString());
        assertEquals(resource("/contract/openapi.yaml"), openapi.body());
    }

    /** Records and {@code @JsonInclude(NON_NULL)} fields, written by MVC. */
    @Test
    void providerCatalog_isWrittenAsBefore() throws Exception {
        Reply r = get(BASE + "/providers/catalog");
        assertEquals(200, r.status(), r.toString());
        assertEquals(JSON.readTree(resource("/boot/providers-catalog.json")), r.json(), r.body());
    }

    @Test
    void receipts_disabledByBlankSecret_answer403() throws Exception {
        Reply r = post(BASE + "/receipts/novu", JSON_TYPE, "{\"transactionId\":\"t\",\"status\":\"delivered\"}");
        assertEquals(403, r.status(), r.toString());
        assertEquals(JSON.readTree("{\"error\":\"receipts are disabled (novu.bridge.receipts.secret is blank)\"}"), r.json());
    }

    @Test
    void health_isUp() throws Exception {
        Reply r = get("/novu-bridge/health");
        assertEquals(200, r.status(), r.toString());
        assertEquals("UP", r.json().path("status").asText(), r.body());
    }

}
