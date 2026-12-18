package org.egov.config.service.validator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.egov.config.utils.CustomException;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Schema validation contract of {@link ConfigDataValidator}: the error codes clients get back,
 * and the cases that used to break (a failing "not", non-object data, remote references).
 */
class ConfigDataValidatorSchemaTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Trimmed copy of the MDMS TemplateBinding schema (draft-07, with the x-* keywords MDMS adds). */
    private static final String TEMPLATE_BINDING = """
            {
              "$schema": "http://json-schema.org/draft-07/schema#",
              "type": "object",
              "x-unique": ["tenantId", "eventName", "channel", "locale"],
              "x-security": ["novuApiKey"],
              "properties": {
                "tenantId":   {"type": "string"},
                "eventName":  {"type": "string"},
                "channel":    {"type": "string"},
                "templateId": {"type": "string"},
                "locale":     {"type": "string", "pattern": "^[a-z]{2}_[A-Z]{2}$"},
                "contentSid": {"type": "string", "pattern": "^HX[a-fA-F0-9]{32}$"},
                "paramOrder": {"type": "array", "items": {"type": "string"}},
                "retries":    {"type": "integer"}
              },
              "required": ["tenantId", "eventName", "channel", "templateId", "locale"]
            }""";

    private final ConfigDataValidator validator = new ConfigDataValidator(null, null);

    private void validate(String schema, String data) throws Exception {
        validator.validateDataAgainstSchema(MAPPER.readTree(data), new JSONObject(schema));
    }

    private Map<String, String> errors(String schema, String data) {
        CustomException e = assertThrows(CustomException.class, () -> validate(schema, data));
        return e.getErrors();
    }

    @Test
    void validRecordPasses() {
        assertDoesNotThrow(() -> validate(TEMPLATE_BINDING, """
                {"tenantId": "pg.citya", "eventName": "complaint-assigned", "channel": "SMS",
                 "templateId": "t1", "locale": "en_IN", "paramOrder": ["a", "b"], "retries": 1.0}"""));
    }

    @Test
    void singleViolationIsReportedAsInvalidData() {
        Map<String, String> errors = errors(TEMPLATE_BINDING, """
                {"tenantId": "pg.citya", "eventName": "e", "channel": "SMS", "locale": "en_IN"}""");
        assertEquals(1, errors.size());
        assertTrue(errors.containsKey("INVALID_DATA"), errors.toString());
        assertTrue(errors.get("INVALID_DATA").contains("templateId"), errors.toString());
    }

    @Test
    void severalViolationsAreReportedPerKeyword() {
        Map<String, String> errors = errors(TEMPLATE_BINDING, """
                {"eventName": "e", "channel": "SMS", "templateId": "t", "locale": "english",
                 "retries": "three"}""");
        assertEquals(java.util.Set.of("INVALID_DATA_REQUIRED", "INVALID_DATA_PATTERN", "INVALID_DATA_TYPE"),
                errors.keySet());
    }

    /** everit 1.5.1 with any org.json after 20160810 threw NoSuchMethodError (HTTP 500) here. */
    @Test
    void failingNotIsAValidationError() {
        String schema = """
                {"type": "object", "properties": {"code": {"not": {"type": "string"}}}}""";
        Map<String, String> errors = errors(schema, """
                {"code": "a string"}""");
        assertEquals(java.util.Set.of("INVALID_DATA"), errors.keySet());
    }

    /** Converting a non-object to org.json's JSONObject used to fail with a JSONException (HTTP 500). */
    @Test
    void nonObjectDataIsAValidationError() {
        Map<String, String> errors = errors(TEMPLATE_BINDING, "[1, 2]");
        assertEquals(java.util.Set.of("INVALID_DATA"), errors.keySet());
    }

    @Test
    void remoteReferencesAreNeverFetched() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            byte[] body = "{\"type\": \"string\"}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String schema = "{\"type\": \"object\", \"properties\": {\"code\": {\"$ref\": \"http://127.0.0.1:"
                    + server.getAddress().getPort() + "/remote.json\"}}}";
            assertThrows(RuntimeException.class, () -> validate(schema, "{\"code\": 1}"));
            assertEquals(0, hits.get(), "the validator fetched a remote $ref");
        } finally {
            server.stop(0);
        }
    }
}
