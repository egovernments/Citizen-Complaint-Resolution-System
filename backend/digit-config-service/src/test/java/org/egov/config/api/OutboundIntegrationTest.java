package org.egov.config.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.egov.config.support.HttpApi;
import org.egov.config.support.HttpApi.Resp;
import org.egov.config.support.StubHttpServer;
import org.egov.config.support.StubHttpServer.Recorded;
import org.egov.config.support.StubHttpServer.Reply;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Outbound HTTP contract with MDMS v2 (schema search) and egov-enc-service (encrypt /
 * decrypt), with schema validation and encryption switched on as in the Helm deployment.
 * The downstream services are a real HTTP server, so the test checks the URL, method,
 * headers and JSON body the service puts on the wire, and how it reads the replies.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OutboundIntegrationTest {

    static final StubHttpServer STUB = StubHttpServer.start();
    static final String MDMS_PATH = "/mdms-v2/schema/v1/_search";
    static final String ENC_PATH = "/egov-enc-service/crypto/v1/_encrypt";
    static final String DEC_PATH = "/egov-enc-service/crypto/v1/_decrypt";

    static final String TEMPLATE_BINDING = """
            {"type":"object","title":"TemplateBinding","$schema":"http://json-schema.org/draft-07/schema#",
             "required":["eventName","channel","templateId","locale"],
             "x-unique":["eventName","channel","locale"],
             "properties":{"locale":{"type":"string","pattern":"^[a-z]{2}_[A-Z]{2}$"},
               "channel":{"type":"string"},"eventName":{"type":"string"},"templateId":{"type":"string"},
               "novuApiKey":{"type":"string"}},
             "x-security":["novuApiKey"]}
            """;
    static final String PROVIDER_DETAIL = """
            {"type":"object","title":"ProviderDetail","$schema":"http://json-schema.org/draft-07/schema#",
             "required":["providerName","channel","priority"],
             "x-unique":["providerName","channel","priority"],
             "properties":{"channel":{"type":"string"},"priority":{"type":"integer"},
               "credentials":{"type":"object"},"novuApiKey":{"type":"string"},"providerName":{"type":"string"}},
             "x-security":["credentials","novuApiKey"]}
            """;
    static final String NO_UNIQUE = """
            {"type":"object","properties":{"a":{"type":"string"}}}
            """;
    static final String NESTED_UNIQUE = """
            {"type":"object","x-unique":["meta.code","channel"]}
            """;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("mdms.v2.validation.enabled", () -> "true");
        r.add("mdms.v2.host", STUB::baseUrl);
        r.add("mdms.v2.schema.search.path", () -> MDMS_PATH);
        r.add("encryption.service.enabled", () -> "true");
        r.add("egov.enc.host", STUB::baseUrl);
        r.add("egov.enc.encrypt.endpoint", () -> ENC_PATH);
        r.add("egov.enc.decrypt.endpoint", () -> DEC_PATH);
        r.add("state.level.tenantid", () -> "statex");
    }

    @AfterAll
    static void stopStub() {
        STUB.close();
    }

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private HttpApi api;

    @BeforeEach
    void setUp() {
        api = new HttpApi("http://127.0.0.1:" + port + "/config-service");
        STUB.reset();
        Map<String, String> schemas = Map.of(
                "TemplateBinding", TEMPLATE_BINDING,
                "ProviderDetail", PROVIDER_DETAIL,
                "NoUnique", NO_UNIQUE,
                "NestedUnique", NESTED_UNIQUE);
        STUB.on(MDMS_PATH, req -> {
            String code = HttpApi.parse(req.body()).at("/SchemaDefCriteria/codes/0").asText();
            if (code.equals("Broken")) {
                return Reply.status(500, "{\"Errors\":[{\"code\":\"BOOM\"}]}");
            }
            if (code.equals("NoDefinition")) {
                return Reply.json("{\"SchemaDefinitions\":[{\"code\":\"NoDefinition\"}]}");
            }
            String def = schemas.get(code);
            return def == null
                    ? Reply.json("{\"ResponseInfo\":null,\"SchemaDefinitions\":[]}")
                    : Reply.json("{\"ResponseInfo\":null,\"SchemaDefinitions\":[{\"code\":\"" + code
                    + "\",\"definition\":" + def + "}]}");
        });
        STUB.on(ENC_PATH, req -> {
            ArrayNode out = HttpApi.JSON.createArrayNode();
            for (JsonNode e : HttpApi.parse(req.body()).get("encryptionRequests")) {
                if (e.get("value").asText().equals("boom")) {
                    return Reply.status(500, "{\"Errors\":[{\"code\":\"ENC_FAIL\"}]}");
                }
                out.add("ENC(" + e.get("value").asText() + ")");
            }
            return Reply.json(out.toString());
        });
        STUB.on(DEC_PATH, req -> {
            ArrayNode out = HttpApi.JSON.createArrayNode();
            for (JsonNode e : HttpApi.parse(req.body())) {
                String v = e.asText();
                out.add(v.startsWith("ENC(") ? v.substring(4, v.length() - 1) : v);
            }
            return Reply.json(out.toString());
        });
    }

    private static String root() {
        return "r" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private Resp create(String schemaCode, String tenantId, String data) {
        return api.post("/config/v1/_create/" + schemaCode, """
                {"RequestInfo":{"userInfo":{"uuid":"u-1"}},"configData":{"tenantId":"%s","data":%s}}
                """.formatted(tenantId, data));
    }

    private JsonNode storedData(String id) {
        return HttpApi.parse(jdbcTemplate.queryForObject("SELECT data FROM eg_config_data WHERE id = ?", String.class, id));
    }

    private int rows(String tenantId) {
        Integer n = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM eg_config_data WHERE tenantid = ?", Integer.class, tenantId);
        return n == null ? 0 : n;
    }

    private static void assertJsonPost(Recorded req, String path) {
        assertThat(req.method()).isEqualTo("POST");
        assertThat(req.path()).isEqualTo(path);
        assertThat(req.header("Content-Type")).startsWith("application/json");
        assertThat(req.header("Accept")).contains("application/json");
    }

    @Test
    void createFetchesTheSchemaFromMdmsAndComputesTheUniqueIdentifier() {
        String r = root();
        Resp resp = create("TemplateBinding", r + ".citya",
                "{\"eventName\":\"EVT\",\"channel\":\"WHATSAPP\",\"templateId\":\"tpl-1\",\"locale\":\"en_IN\"}");
        assertThat(resp.status()).as(resp.raw()).isEqualTo(201);
        assertThat(resp.json().get("configData").get(0).get("uniqueIdentifier").asText()).isEqualTo("EVT.WHATSAPP.en_IN");

        List<Recorded> mdms = STUB.requests(MDMS_PATH);
        assertThat(mdms).hasSize(1);
        assertJsonPost(mdms.get(0), MDMS_PATH);
        assertThat(HttpApi.parse(mdms.get(0).body())).isEqualTo(HttpApi.parse(
                "{\"RequestInfo\":{},\"SchemaDefCriteria\":{\"tenantId\":\"" + r + "\",\"codes\":[\"TemplateBinding\"]}}"));
        assertThat(STUB.requests(ENC_PATH)).as("no x-security value present, so no encrypt call").isEmpty();
    }

    @Test
    void stateLevelTenantIsSentAsIs() {
        String r = root();
        Resp resp = create("NestedUnique", r, "{\"meta\":{\"code\":\"M1\"},\"channel\":\"SMS\"}");
        assertThat(resp.status()).as(resp.raw()).isEqualTo(201);
        assertThat(resp.json().get("configData").get(0).get("uniqueIdentifier").asText())
                .as("x-unique supports nested paths").isEqualTo("M1.SMS");
        assertThat(HttpApi.parse(STUB.requests(MDMS_PATH).get(0).body()).at("/SchemaDefCriteria/tenantId").asText())
                .isEqualTo(r);
    }

    @Test
    void securityFieldsAreEncryptedOnCreateAndDecryptedOnSearchAndResolve() {
        String r = root();
        String t = r + ".citya";
        Resp resp = create("ProviderDetail", t, """
                {"providerName":"twilio","channel":"WHATSAPP","priority":1,
                 "credentials":{"accountSid":"AC1","authToken":"tok"},"novuApiKey":"nk-1"}
                """);
        assertThat(resp.status()).as(resp.raw()).isEqualTo(201);
        JsonNode cd = resp.json().get("configData").get(0);
        assertThat(cd.get("uniqueIdentifier").asText()).isEqualTo("twilio.WHATSAPP.1");
        assertThat(cd.get("data").get("credentials").asText()).isEqualTo("ENC({accountSid=AC1, authToken=tok})");
        assertThat(cd.get("data").get("novuApiKey").asText()).isEqualTo("ENC(nk-1)");

        List<Recorded> enc = STUB.requests(ENC_PATH);
        assertThat(enc).hasSize(1);
        assertJsonPost(enc.get(0), ENC_PATH);
        assertThat(HttpApi.parse(enc.get(0).body())).isEqualTo(HttpApi.parse("""
                {"encryptionRequests":[
                  {"tenantId":"statex","type":"Normal","value":"{accountSid=AC1, authToken=tok}"},
                  {"tenantId":"statex","type":"Normal","value":"nk-1"}]}
                """));

        String id = cd.get("id").asText();
        JsonNode stored = storedData(id);
        assertThat(stored.get("novuApiKey").asText()).isEqualTo("ENC(nk-1)");
        assertThat(stored.get("credentials").asText()).isEqualTo("ENC({accountSid=AC1, authToken=tok})");
        assertThat(stored.get("providerName").asText()).isEqualTo("twilio");

        Resp search = api.post("/config/v1/_search",
                "{\"RequestInfo\":{},\"criteria\":{\"tenantId\":\"" + t + "\",\"ids\":[\"" + id + "\"]}}");
        assertThat(search.status()).as(search.raw()).isEqualTo(200);
        JsonNode data = search.json().get("configData").get(0).get("data");
        assertThat(data.get("novuApiKey").asText()).isEqualTo("nk-1");
        assertThat(data.get("credentials")).as("Java-toString credentials come back as an object")
                .isEqualTo(HttpApi.parse("{\"accountSid\":\"AC1\",\"authToken\":\"tok\"}"));
        List<Recorded> dec = STUB.requests(DEC_PATH);
        assertThat(dec).hasSize(1);
        assertJsonPost(dec.get(0), DEC_PATH);
        assertThat(HttpApi.parse(dec.get(0).body())).isEqualTo(HttpApi.parse(
                "[\"ENC({accountSid=AC1, authToken=tok})\",\"ENC(nk-1)\"]"));

        Resp resolved = api.post("/config/v1/_resolve",
                "{\"RequestInfo\":{},\"resolveRequest\":{\"schemaCode\":\"ProviderDetail\",\"tenantId\":\"" + t
                        + ".ward9\",\"criteria\":{\"providerName\":\"twilio\"}}}");
        assertThat(resolved.status()).as(resolved.raw()).isEqualTo(200);
        assertThat(resolved.json().get("configData").get("data").get("novuApiKey").asText()).isEqualTo("nk-1");
        assertThat(resolved.json().get("resolutionMeta").get("matchedTenant").asText()).isEqualTo(t);
        assertThat(STUB.requests(DEC_PATH)).hasSize(2);
    }

    @Test
    void updateReencryptsAndValidates() {
        String t = root();
        Resp created = create("TemplateBinding", t,
                "{\"eventName\":\"E\",\"channel\":\"SMS\",\"templateId\":\"x\",\"locale\":\"en_IN\",\"novuApiKey\":\"k1\"}");
        assertThat(created.status()).as(created.raw()).isEqualTo(201);
        String id = created.json().get("configData").get(0).get("id").asText();

        Resp upd = api.post("/config/v1/_update/TemplateBinding", """
                {"RequestInfo":{"userInfo":{"uuid":"u-2"}},"configData":{"id":"%s",
                 "data":{"eventName":"E","channel":"SMS","templateId":"y","locale":"en_IN","novuApiKey":"k2"}}}
                """.formatted(id));
        assertThat(upd.status()).as(upd.raw()).isEqualTo(200);
        assertThat(storedData(id).get("novuApiKey").asText()).isEqualTo("ENC(k2)");
        assertThat(storedData(id).get("templateId").asText()).isEqualTo("y");
        List<Recorded> enc = STUB.requests(ENC_PATH);
        assertThat(HttpApi.parse(enc.get(enc.size() - 1).body()).at("/encryptionRequests/0/value").asText()).isEqualTo("k2");

        Resp bad = api.post("/config/v1/_update/TemplateBinding", """
                {"RequestInfo":{},"configData":{"id":"%s","data":{"eventName":"E","channel":"SMS","locale":"en_IN"}}}
                """.formatted(id));
        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.json().get("Errors").get(0).get("code").asText()).isEqualTo("INVALID_DATA");
        assertThat(storedData(id).get("templateId").asText()).as("rejected update is not stored").isEqualTo("y");
    }

    @Test
    void schemaViolationsAreReportedWithTheirKeyword() {
        String t = root();
        Resp one = create("TemplateBinding", t, "{\"eventName\":\"E\",\"channel\":\"SMS\",\"locale\":\"en_IN\"}");
        assertThat(one.status()).isEqualTo(400);
        assertThat(one.json().get("Errors")).hasSize(1);
        assertThat(one.json().get("Errors").get(0).get("code").asText()).isEqualTo("INVALID_DATA");
        assertThat(one.json().get("Errors").get(0).get("message").asText()).isEqualTo("required key [templateId] not found");

        Resp two = create("TemplateBinding", t,
                "{\"eventName\":\"E\",\"channel\":\"SMS\",\"locale\":\"english\"}");
        assertThat(two.status()).isEqualTo(400);
        List<String> codes = two.json().findValuesAsText("code");
        assertThat(codes).containsExactlyInAnyOrder("INVALID_DATA_REQUIRED", "INVALID_DATA_PATTERN");
        assertThat(rows(t)).isZero();
    }

    @Test
    void mdmsFailuresMapToTheirErrorCodes() {
        String t = root();
        Resp unknown = create("Nope", t, "{}");
        assertThat(unknown.status()).isEqualTo(400);
        assertThat(unknown.json().get("Errors").get(0).get("code").asText()).isEqualTo("CFG_SCHEMA_NOT_FOUND");
        assertThat(unknown.json().get("Errors").get(0).get("message").asText())
                .isEqualTo("No MDMS v2 schema found for configCode=Nope");

        Resp broken = create("Broken", t, "{}");
        assertThat(broken.status()).isEqualTo(400);
        assertThat(broken.json().get("Errors").get(0).get("code").asText()).isEqualTo("MDMS_VALIDATION_FAILED");
        assertThat(broken.json().get("Errors").get(0).get("message").asText())
                .startsWith("Could not fetch config schema from MDMS v2: ").contains("500");

        Resp noDef = create("NoDefinition", t, "{}");
        assertThat(noDef.json().get("Errors").get(0).get("code").asText()).isEqualTo("CFG_SCHEMA_NO_DEFINITION");

        Resp noUnique = create("NoUnique", t, "{\"a\":\"x\"}");
        assertThat(noUnique.status()).isEqualTo(400);
        assertThat(noUnique.json().get("Errors").get(0).get("code").asText()).isEqualTo("SCHEMA_MISSING_X_UNIQUE");

        Resp emptyUnique = create("NestedUnique", t, "{\"meta\":{\"code\":\"M\"},\"channel\":\"\"}");
        assertThat(emptyUnique.json().get("Errors").get(0).get("code").asText()).isEqualTo("UNIQUE_FIELD_EMPTY");
        assertThat(emptyUnique.json().get("Errors").get(0).get("message").asText())
                .isEqualTo("Value for unique field 'channel' cannot be empty");
        assertThat(rows(t)).isZero();
    }

    /**
     * MDMS_VALIDATION_FAILED reaches API clients with the Spring Boot 3 text: status, reason and
     * body of the MDMS reply, and nothing about where MDMS lives. Spring 7's exception message
     * adds {@code on POST request for "<MDMS URL>"}; the service rebuilds the old text instead.
     */
    @Test
    void mdmsErrorReplyMessageIsTheBoot3TextWithoutTheMdmsUrl() {
        Resp broken = create("Broken", root(), "{}");
        assertThat(broken.status()).isEqualTo(400);
        assertThat(broken.json().get("Errors").get(0).get("code").asText()).isEqualTo("MDMS_VALIDATION_FAILED");
        String message = broken.json().get("Errors").get(0).get("message").asText();
        assertThat(message).isEqualTo("Could not fetch config schema from MDMS v2: "
                + "500 Internal Server Error: \"{\"Errors\":[{\"code\":\"BOOM\"}]}\"");
        assertNoMdmsLocation(message);

        STUB.on(MDMS_PATH, req -> Reply.status(502, ""));
        Resp empty = create("TemplateBinding", root(), "{}");
        assertThat(empty.json().get("Errors").get(0).get("code").asText()).isEqualTo("MDMS_VALIDATION_FAILED");
        String emptyMessage = empty.json().get("Errors").get(0).get("message").asText();
        assertThat(emptyMessage).isEqualTo("Could not fetch config schema from MDMS v2: 502 Bad Gateway: [no body]");
        assertNoMdmsLocation(emptyMessage);
    }

    private static void assertNoMdmsLocation(String message) {
        assertThat(message)
                .doesNotContainIgnoringCase("http")
                .doesNotContain("127.0.0.1")
                .doesNotContain("localhost")
                .doesNotContain(STUB.baseUrl().replaceFirst("^https?://", ""))
                .doesNotContain(MDMS_PATH)
                .doesNotContain("request for");
    }

    @Test
    void encryptionServiceErrorFailsTheCreateAndStoresNothing() {
        String t = root();
        Resp resp = create("TemplateBinding", t,
                "{\"eventName\":\"E\",\"channel\":\"SMS\",\"templateId\":\"x\",\"locale\":\"en_IN\",\"novuApiKey\":\"boom\"}");
        assertThat(resp.status()).isEqualTo(400);
        assertThat(resp.json().get("Errors").get(0).get("code").asText()).isEqualTo("ENCRYPTION_HTTP_ERROR");
        assertThat(resp.json().get("Errors").get(0).get("message").asText())
                .startsWith("HTTP error from encryption service: 500");
        assertThat(rows(t)).isZero();
    }

    @Test
    void decryptionServiceErrorFailsTheSearch() {
        String t = root();
        Resp created = create("TemplateBinding", t,
                "{\"eventName\":\"E\",\"channel\":\"SMS\",\"templateId\":\"x\",\"locale\":\"en_IN\",\"novuApiKey\":\"k\"}");
        assertThat(created.status()).as(created.raw()).isEqualTo(201);
        STUB.on(DEC_PATH, req -> Reply.status(503, "{}"));
        Resp search = api.post("/config/v1/_search", "{\"RequestInfo\":{},\"criteria\":{\"tenantId\":\"" + t + "\"}}");
        assertThat(search.status()).isEqualTo(400);
        assertThat(search.json().get("Errors").get(0).get("code").asText()).isEqualTo("DECRYPTION_HTTP_ERROR");
    }
}
