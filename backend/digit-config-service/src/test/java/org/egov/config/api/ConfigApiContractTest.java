package org.egov.config.api;

import com.fasterxml.jackson.databind.JsonNode;
import org.egov.config.support.HttpApi;
import org.egov.config.support.HttpApi.Resp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wire-level contract of the four config endpoints and the health endpoint, driven over
 * real HTTP against the embedded server (H2, MDMS validation and encryption off: the
 * default test profile). Pins the JSON shapes (key names, nulls, numbers, unknown fields),
 * the HTTP status codes and the error-body shape, i.e. everything a Spring / Jackson
 * upgrade could silently change.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConfigApiContractTest {

    private static final String UUID_RE = "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$";

    @Value("${local.server.port}")
    private int port;

    private HttpApi api;

    @BeforeEach
    void setUp() {
        api = new HttpApi("http://127.0.0.1:" + port + "/config-service");
    }

    private static String root() {
        return "t" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static String requestInfo(String uuid) {
        return """
                {"apiId":"config-api","ver":"1.0","ts":1700000000000,"msgId":"msg-123|en_IN",
                 "authToken":"tok","userInfo":{"uuid":"%s","id":42,"userName":"admin","type":"EMPLOYEE",
                 "tenantId":"pg","roles":[{"code":"SUPERUSER","name":"Super User","tenantId":"pg"}]}}
                """.formatted(uuid);
    }

    private static String createBody(String requestInfo, String tenantId, String uid, String data) {
        return """
                {"RequestInfo": %s,
                 "configData": {"tenantId": "%s", "uniqueIdentifier": "%s", "data": %s}}
                """.formatted(requestInfo, tenantId, uid, data);
    }

    private JsonNode create(String schemaCode, String tenantId, String uid, String data) {
        Resp r = api.post("/config/v1/_create/" + schemaCode, createBody(requestInfo("creator"), tenantId, uid, data));
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        return r.json().get("configData").get(0);
    }

    private Resp search(String criteria) {
        return api.post("/config/v1/_search", "{\"RequestInfo\":{},\"criteria\":" + criteria + "}");
    }

    private Resp resolve(String schemaCode, String tenantId, String criteria) {
        String c = criteria == null ? "" : ",\"criteria\":" + criteria;
        return api.post("/config/v1/_resolve", """
                {"RequestInfo":{},"resolveRequest":{"schemaCode":"%s","tenantId":"%s"%s}}
                """.formatted(schemaCode, tenantId, c));
    }

    private Resp update(String schemaCode, String id, String data, Boolean isActive, String uuid) {
        String active = isActive == null ? "" : ",\"isActive\":" + isActive;
        return api.post("/config/v1/_update/" + schemaCode, """
                {"RequestInfo": %s, "configData": {"id":"%s","data":%s%s}}
                """.formatted(requestInfo(uuid), id, data, active));
    }

    private static Set<String> keys(JsonNode node) {
        Set<String> out = new HashSet<>();
        Iterator<String> it = node.fieldNames();
        it.forEachRemaining(out::add);
        return out;
    }

    private static List<String> ids(JsonNode configData) {
        List<String> out = new ArrayList<>();
        configData.forEach(n -> out.add(n.get("uniqueIdentifier").asText()));
        return out;
    }

    private static void assertError(Resp r, int status, String code, String message) {
        assertThat(r.status()).as(r.raw()).isEqualTo(status);
        assertThat(r.contentType()).startsWith("application/json");
        JsonNode body = r.json();
        assertThat(keys(body)).containsExactlyInAnyOrder("ResponseInfo", "Errors");
        JsonNode info = body.get("ResponseInfo");
        assertThat(info.get("status").asText()).isEqualTo("failed");
        assertThat(info.get("ts").isIntegralNumber()).isTrue();
        assertThat(info.has("apiId") && info.get("apiId").isNull()).isTrue();
        JsonNode errors = body.get("Errors");
        assertThat(errors.isArray()).isTrue();
        assertThat(errors).hasSize(1);
        JsonNode e = errors.get(0);
        assertThat(keys(e)).containsExactlyInAnyOrder("code", "message", "description");
        assertThat(e.get("code").asText()).isEqualTo(code);
        assertThat(e.get("description").isNull()).isTrue();
        if (message != null) {
            assertThat(e.get("message").asText()).isEqualTo(message);
        }
    }

    // ---------------------------------------------------------------- create / response shape

    @Test
    void createReturns201WithFullResponseShape() {
        String t = root() + ".citya";
        long before = System.currentTimeMillis();
        Resp r = api.post("/config/v1/_create/TemplateBinding", createBody(requestInfo("user-uuid-1"), t,
                "EVT.WHATSAPP", "{\"eventName\":\"EVT\",\"channel\":\"WHATSAPP\"}"));
        long after = System.currentTimeMillis();

        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        assertThat(r.contentType()).startsWith("application/json");
        JsonNode body = r.json();
        assertThat(keys(body)).containsExactlyInAnyOrder("ResponseInfo", "configData", "pagination");
        assertThat(body.get("pagination").isNull()).as("pagination is serialised as an explicit null").isTrue();

        JsonNode info = body.get("ResponseInfo");
        assertThat(keys(info)).containsExactlyInAnyOrder("apiId", "ver", "ts", "resMsgId", "msgId", "status");
        assertThat(info.get("apiId").asText()).isEqualTo("config-api");
        assertThat(info.get("ver").asText()).isEqualTo("1.0");
        assertThat(info.get("msgId").asText()).isEqualTo("msg-123|en_IN");
        assertThat(info.get("resMsgId").asText()).isEqualTo("msg-123|en_IN");
        assertThat(info.get("status").asText()).isEqualTo("successful");
        assertThat(info.get("ts").isIntegralNumber()).isTrue();
        assertThat(info.get("ts").asLong()).isBetween(before, after);

        assertThat(body.get("configData").isArray()).isTrue();
        assertThat(body.get("configData")).hasSize(1);
        JsonNode cd = body.get("configData").get(0);
        assertThat(keys(cd)).containsExactlyInAnyOrder("id", "tenantId", "schemaCode", "uniqueIdentifier",
                "data", "isActive", "auditDetails");
        assertThat(cd.get("id").asText()).matches(UUID_RE);
        assertThat(cd.get("tenantId").asText()).isEqualTo(t);
        assertThat(cd.get("schemaCode").asText()).isEqualTo("TemplateBinding");
        assertThat(cd.get("uniqueIdentifier").asText()).isEqualTo("EVT.WHATSAPP");
        assertThat(cd.get("isActive").isBoolean()).isTrue();
        assertThat(cd.get("isActive").asBoolean()).as("isActive defaults to true").isTrue();

        JsonNode audit = cd.get("auditDetails");
        assertThat(keys(audit)).containsExactlyInAnyOrder("createdBy", "createdTime", "lastModifiedBy", "lastModifiedTime");
        assertThat(audit.get("createdBy").asText()).isEqualTo("user-uuid-1");
        assertThat(audit.get("lastModifiedBy").asText()).isEqualTo("user-uuid-1");
        assertThat(audit.get("createdTime").isIntegralNumber()).isTrue();
        assertThat(audit.get("createdTime").asLong()).isBetween(before, after);
        assertThat(audit.get("lastModifiedTime").asLong()).isEqualTo(audit.get("createdTime").asLong());
    }

    @Test
    void jsonDataRoundTripsExactlyThroughCreateAndSearch() {
        String t = root();
        String data = """
                {"text":"नमस्ते — Olá, São Tomé ✓","quote":"a\\"b\\\\c","big":9007199254740993,
                 "neg":-17,"dec":0.1,"money":12.5,"flag":false,"nothing":null,"emptyObj":{},"emptyArr":[],
                 "when":"2026-12-01T10:15:30+05:30","a.b":"dotted key",
                 "nested":{"list":[{"k":1},{"k":2,"inner":[true,null,"x"]}],"deep":{"deeper":{"v":"ok"}}}}
                """;
        JsonNode expected = HttpApi.parse(data);

        JsonNode created = create("RoundTrip", t, "rt-1", data);
        assertThat(created.get("data")).isEqualTo(expected);

        Resp r = search("{\"tenantId\":\"" + t + "\",\"ids\":[\"" + created.get("id").asText() + "\"]}");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json().get("configData").get(0).get("data")).isEqualTo(expected);
        assertThat(r.raw()).as("no precision loss on large integers").contains("9007199254740993");
        assertThat(r.raw()).as("UTF-8 text survives").contains("नमस्ते — Olá, São Tomé ✓");
        assertThat(r.json().get("configData").get(0).get("data").get("nothing").isNull()).isTrue();
        assertThat(r.json().get("configData").get(0).get("data").get("when").isTextual())
                .as("date-like strings stay strings").isTrue();
    }

    @Test
    void unknownFieldsInRequestsAreIgnored() {
        String t = root();
        Resp r = api.post("/config/v1/_create/Lenient", """
                {"extraTop":1,
                 "RequestInfo":{"requesterId":"system","correlationId":"c-1","userInfo":{"uuid":"u1","unknownUserField":[1,2]}},
                 "configData":{"tenantId":"%s","uniqueIdentifier":"len-1","data":{"x":1},"foo":"bar"}}
                """.formatted(t));
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        assertThat(r.json().get("configData").get(0).has("foo")).isFalse();

        Resp s = search("{\"tenantId\":\"" + t + "\",\"unknownCriterion\":true}");
        assertThat(s.status()).as(s.raw()).isEqualTo(200);
        assertThat(s.json().get("configData")).hasSize(1);
    }

    @Test
    void explicitNullsInRequestAreAcceptedAndNullFieldsAreSerialised() {
        String t = root();
        Resp r = api.post("/config/v1/_create/Nulls", """
                {"RequestInfo":{"apiId":null,"userInfo":null},
                 "configData":{"tenantId":"%s","uniqueIdentifier":"n-1","isActive":null,"data":{"v":null}}}
                """.formatted(t));
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        JsonNode body = r.json();
        assertThat(body.get("ResponseInfo").get("apiId").isNull()).isTrue();
        assertThat(body.get("ResponseInfo").get("msgId").isNull()).isTrue();
        JsonNode cd = body.get("configData").get(0);
        assertThat(cd.get("isActive").asBoolean()).isTrue();
        assertThat(cd.get("auditDetails").has("createdBy")).isTrue();
        assertThat(cd.get("auditDetails").get("createdBy").isNull()).isTrue();
        assertThat(cd.get("data").get("v").isNull()).isTrue();
    }

    // ---------------------------------------------------------------- bean validation errors

    @Test
    void missingRequestInfoIsA400WithInvalidField() {
        assertError(api.post("/config/v1/_create/X", "{\"configData\":{\"tenantId\":\"pg\",\"data\":{}}}"),
                400, "INVALID_FIELD", "requestInfo: must not be null");
        assertError(api.post("/config/v1/_update/X", "{\"configData\":{\"id\":\"abc\",\"data\":{}}}"),
                400, "INVALID_FIELD", "requestInfo: must not be null");
    }

    @Test
    void missingBodyObjectsAreA400WithInvalidField() {
        assertError(api.post("/config/v1/_create/X", "{\"RequestInfo\":{}}"),
                400, "INVALID_FIELD", "configData: must not be null");
        assertError(api.post("/config/v1/_search", "{\"RequestInfo\":{}}"),
                400, "INVALID_FIELD", "criteria: must not be null");
        assertError(api.post("/config/v1/_resolve", "{\"RequestInfo\":{}}"),
                400, "INVALID_FIELD", "resolveRequest: must not be null");
    }

    @Test
    void nestedResolveParamsAreValidated() {
        Resp r = api.post("/config/v1/_resolve", "{\"RequestInfo\":{},\"resolveRequest\":{}}");
        assertThat(r.status()).isEqualTo(400);
        Set<String> messages = new HashSet<>();
        r.json().get("Errors").forEach(e -> {
            assertThat(e.get("code").asText()).isEqualTo("INVALID_FIELD");
            messages.add(e.get("message").asText());
        });
        assertThat(messages).containsExactlyInAnyOrder(
                "resolveRequest.schemaCode: must not be null",
                "resolveRequest.tenantId: must not be null");
    }

    // ---------------------------------------------------------------- business-rule errors

    @Test
    void businessRuleViolationsAreA400WithTheirCode() {
        assertError(api.post("/config/v1/_create/X", "{\"RequestInfo\":{},\"configData\":{\"data\":{}}}"),
                400, "INVALID_TENANT_ID", "tenantId is required");
        assertError(api.post("/config/v1/_create/X", "{\"RequestInfo\":{},\"configData\":{\"tenantId\":\"  \",\"data\":{}}}"),
                400, "INVALID_TENANT_ID", "tenantId is required");
        assertError(api.post("/config/v1/_create/X", "{\"RequestInfo\":{},\"configData\":{\"tenantId\":\"pg\"}}"),
                400, "INVALID_DATA", "data is required");
        assertError(api.post("/config/v1/_create/X", "{\"RequestInfo\":{},\"configData\":{\"tenantId\":\"pg\",\"data\":{}}}"),
                400, "MISSING_UNIQUE_IDENTIFIER", "uniqueIdentifier is required when schema validation is disabled");
        assertError(api.post("/config/v1/_update/X", "{\"RequestInfo\":{},\"configData\":{\"data\":{}}}"),
                400, "INVALID_ID", "id is required for update");
        assertError(update("X", "no-such-id", "{}", null, "u"),
                400, "CONFIG_NOT_FOUND", "No config entry found with id=no-such-id");
    }

    @Test
    void duplicateActiveRecordIsRejected() {
        String t = root();
        create("Dup", t, "same", "{\"v\":1}");
        Resp r = api.post("/config/v1/_create/Dup", createBody("{}", t, "same", "{\"v\":2}"));
        assertError(r, 400, "DUPLICATE_RECORD",
                "Record already exists for schemaCode=Dup uniqueIdentifier=same tenantId=" + t);
        assertThat(search("{\"tenantId\":\"" + t + "\"}").json().get("configData")).hasSize(1);
    }

    @Test
    void recreatingADeactivatedRecordHitsTheTableKeyAndIsA500() {
        // checkDuplicate only looks at active rows, so a deactivated row lets the create
        // through to the INSERT, where the (tenantid, schemacode, uniqueidentifier) primary
        // key refuses it. Current behaviour: the catch-all handler turns that into a 500.
        String t = root();
        JsonNode first = create("Reuse", t, "k", "{\"v\":1}");
        assertThat(update("Reuse", first.get("id").asText(), "{\"v\":1}", false, "u").status()).isEqualTo(200);
        assertError(api.post("/config/v1/_create/Reuse", createBody("{}", t, "k", "{\"v\":2}")),
                500, "INTERNAL_SERVER_ERROR", null);
    }

    // ---------------------------------------------------------------- framework errors (catch-all handler)

    @Test
    void malformedJsonIsHandledByTheCatchAllAs500() {
        assertError(api.post("/config/v1/_search", "{\"RequestInfo\": {,,}"), 500, "INTERNAL_SERVER_ERROR", null);
    }

    @Test
    void unsupportedContentTypeIsHandledByTheCatchAllAs500() {
        assertError(api.post("/config/v1/_search", "hello", "text/plain"), 500, "INTERNAL_SERVER_ERROR", null);
    }

    @Test
    void wrongMethodIsHandledByTheCatchAllAs500() {
        assertError(api.get("/config/v1/_search"), 500, "INTERNAL_SERVER_ERROR", null);
    }

    @Test
    void unknownPathIsHandledByTheCatchAllAs500() {
        assertError(api.post("/config/v1/_nope", "{}"), 500, "INTERNAL_SERVER_ERROR", null);
    }

    // ---------------------------------------------------------------- search

    @Test
    void searchFiltersPaginationAndOrdering() throws InterruptedException {
        String t = root() + ".citya";
        JsonNode a = create("TemplateBinding", t, "A", "{\"channel\":\"WHATSAPP\",\"n\":1}");
        Thread.sleep(5);
        JsonNode b = create("TemplateBinding", t, "B", "{\"channel\":\"SMS\",\"n\":2}");
        Thread.sleep(5);
        JsonNode c = create("TemplateBinding", t, "C", "{\"channel\":\"WHATSAPP\",\"n\":3}");
        Thread.sleep(5);
        create("NotificationChannel", t, "WHATSAPP", "{\"code\":\"WHATSAPP\"}");
        create("TemplateBinding", t + "x", "A", "{\"channel\":\"WHATSAPP\"}");

        // defaults: limit 10, offset 0, newest first
        Resp all = search("{\"tenantId\":\"" + t + "\",\"schemaCode\":\"TemplateBinding\"}");
        assertThat(all.status()).isEqualTo(200);
        assertThat(ids(all.json().get("configData"))).containsExactly("C", "B", "A");
        JsonNode p = all.json().get("pagination");
        assertThat(keys(p)).containsExactlyInAnyOrder("totalCount", "limit", "offSet");
        assertThat(p.get("totalCount").asLong()).isEqualTo(3);
        assertThat(p.get("limit").asInt()).isEqualTo(10);
        assertThat(p.get("offSet").asInt()).isEqualTo(0);

        Resp page = search("{\"tenantId\":\"" + t + "\",\"schemaCode\":\"TemplateBinding\",\"limit\":2,\"offset\":1}");
        assertThat(ids(page.json().get("configData"))).containsExactly("B", "A");
        assertThat(page.json().get("pagination").get("totalCount").asLong()).isEqualTo(3);
        assertThat(page.json().get("pagination").get("limit").asInt()).isEqualTo(2);
        assertThat(page.json().get("pagination").get("offSet").asInt()).isEqualTo(1);

        Resp byData = search("{\"tenantId\":\"" + t + "\",\"criteria\":{\"channel\":\"SMS\"}}");
        assertThat(ids(byData.json().get("configData"))).containsExactly("B");
        assertThat(byData.json().get("pagination").get("totalCount").asLong()).isEqualTo(1);

        Resp byIds = search("{\"tenantId\":\"" + t + "\",\"ids\":[\"" + a.get("id").asText() + "\",\""
                + c.get("id").asText() + "\"]}");
        assertThat(ids(byIds.json().get("configData"))).containsExactly("C", "A");

        Resp byUid = search("{\"tenantId\":\"" + t + "\",\"uniqueIdentifiers\":[\"B\"]}");
        assertThat(byUid.json().get("configData")).hasSize(1);
        assertThat(byUid.json().get("configData").get(0).get("id").asText()).isEqualTo(b.get("id").asText());

        Resp bySchemaLess = search("{\"tenantId\":\"" + t + "\"}");
        assertThat(bySchemaLess.json().get("configData")).hasSize(4);

        Resp parent = search("{\"tenantId\":\"" + t.substring(0, t.indexOf('.')) + "\"}");
        assertThat(parent.json().get("configData")).as("search is an exact tenant match, no fallback").isEmpty();
        assertThat(parent.json().get("pagination").get("totalCount").asLong()).isZero();

        assertThat(update("TemplateBinding", a.get("id").asText(), "{\"channel\":\"WHATSAPP\",\"n\":1}", false, "u")
                .status()).isEqualTo(200);
        Resp inactive = search("{\"tenantId\":\"" + t + "\",\"isActive\":false}");
        assertThat(ids(inactive.json().get("configData"))).containsExactly("A");
        Resp active = search("{\"tenantId\":\"" + t + "\",\"schemaCode\":\"TemplateBinding\",\"isActive\":true}");
        assertThat(ids(active.json().get("configData"))).containsExactly("C", "B");
    }

    // ---------------------------------------------------------------- resolve

    @Test
    void resolveWalksTheTenantChainAndSkipsInactiveRows() {
        String schema = "Fallback" + root();
        String r = root();
        create(schema, "*", "U", "{\"level\":\"star\",\"channel\":\"WHATSAPP\"}");
        create(schema, r, "U", "{\"level\":\"state\",\"channel\":\"WHATSAPP\"}");
        JsonNode city = create(schema, r + ".citya", "U", "{\"level\":\"city\",\"channel\":\"WHATSAPP\"}");
        create(schema, r, "V", "{\"level\":\"state-sms\",\"channel\":\"SMS\"}");

        Resp exact = resolve(schema, r + ".citya", null);
        assertThat(exact.status()).as(exact.raw()).isEqualTo(200);
        JsonNode body = exact.json();
        assertThat(keys(body)).containsExactlyInAnyOrder("ResponseInfo", "configData", "resolutionMeta");
        assertThat(body.get("ResponseInfo").get("status").asText()).isEqualTo("successful");
        assertThat(body.get("configData").isObject()).as("resolve returns one object, not a list").isTrue();
        assertThat(body.get("configData").get("data").get("level").asText()).isEqualTo("city");
        assertThat(keys(body.get("resolutionMeta"))).containsExactly("matchedTenant");
        assertThat(body.get("resolutionMeta").get("matchedTenant").asText()).isEqualTo(r + ".citya");

        assertThat(resolve(schema, r + ".citya.ward1", null).json().get("resolutionMeta").get("matchedTenant").asText())
                .isEqualTo(r + ".citya");
        JsonNode state = resolve(schema, r + ".cityb", "{\"channel\":\"WHATSAPP\"}").json();
        assertThat(state.get("resolutionMeta").get("matchedTenant").asText()).isEqualTo(r);
        assertThat(state.get("configData").get("data").get("level").asText()).isEqualTo("state");
        assertThat(resolve(schema, "other" + r + ".x", null).json().get("resolutionMeta").get("matchedTenant").asText())
                .isEqualTo("*");

        JsonNode sms = resolve(schema, r + ".citya", "{\"channel\":\"SMS\"}").json();
        assertThat(sms.get("configData").get("data").get("level").asText()).isEqualTo("state-sms");

        assertThat(update(schema, city.get("id").asText(), "{\"level\":\"city\",\"channel\":\"WHATSAPP\"}", false, "u")
                .status()).isEqualTo(200);
        assertThat(resolve(schema, r + ".citya", "{\"channel\":\"WHATSAPP\"}").json()
                .get("resolutionMeta").get("matchedTenant").asText())
                .as("inactive rows are skipped").isEqualTo(r);

        Resp none = resolve("Missing" + schema, r, null);
        assertThat(none.status()).isEqualTo(400);
        assertThat(none.json().get("Errors").get(0).get("code").asText()).isEqualTo("CONFIG_NOT_RESOLVED");
        assertThat(none.json().get("Errors").get(0).get("message").asText())
                .startsWith("No config found for schemaCode=Missing" + schema + " tenantId=" + r);
    }

    // ---------------------------------------------------------------- update

    @Test
    void updateKeepsIdentityAndCreatorAndPersists() throws InterruptedException {
        String t = root() + ".citya";
        JsonNode created = create("Upd", t, "u-1", "{\"v\":1}");
        String id = created.get("id").asText();
        long createdTime = created.get("auditDetails").get("createdTime").asLong();
        Thread.sleep(5);

        Resp r = api.post("/config/v1/_update/SomethingElse", """
                {"RequestInfo": %s,
                 "configData": {"id":"%s","tenantId":"hijack","uniqueIdentifier":"hijack","isActive":false,
                                "data":{"v":2,"added":[1,2]}}}
                """.formatted(requestInfo("editor"), id));
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(keys(r.json())).containsExactlyInAnyOrder("ResponseInfo", "configData", "pagination");
        JsonNode cd = r.json().get("configData").get(0);
        assertThat(cd.get("id").asText()).isEqualTo(id);
        assertThat(cd.get("tenantId").asText()).as("tenant cannot be changed").isEqualTo(t);
        assertThat(cd.get("schemaCode").asText()).as("schema comes from the stored row").isEqualTo("Upd");
        assertThat(cd.get("uniqueIdentifier").asText()).isEqualTo("u-1");
        assertThat(cd.get("isActive").asBoolean()).isFalse();
        assertThat(cd.get("data")).isEqualTo(HttpApi.parse("{\"v\":2,\"added\":[1,2]}"));
        assertThat(cd.get("auditDetails").get("createdBy").asText()).isEqualTo("creator");
        assertThat(cd.get("auditDetails").get("createdTime").asLong()).isEqualTo(createdTime);
        assertThat(cd.get("auditDetails").get("lastModifiedBy").asText()).isEqualTo("editor");
        assertThat(cd.get("auditDetails").get("lastModifiedTime").asLong()).isGreaterThan(createdTime);

        JsonNode stored = search("{\"tenantId\":\"" + t + "\",\"ids\":[\"" + id + "\"]}").json().get("configData").get(0);
        assertThat(stored.get("data")).isEqualTo(HttpApi.parse("{\"v\":2,\"added\":[1,2]}"));
        assertThat(stored.get("isActive").asBoolean()).isFalse();
        assertThat(stored.get("schemaCode").asText()).isEqualTo("Upd");
        assertThat(stored.get("auditDetails").get("createdBy").asText()).isEqualTo("creator");
        assertThat(stored.get("auditDetails").get("createdTime").asLong()).isEqualTo(createdTime);
        assertThat(stored.get("auditDetails").get("lastModifiedBy").asText()).isEqualTo("editor");

        // isActive omitted on update keeps the stored value
        Resp again = update("Upd", id, "{\"v\":3}", null, "editor2");
        assertThat(again.json().get("configData").get(0).get("isActive").asBoolean()).isFalse();
    }

    // ---------------------------------------------------------------- health

    @Test
    void healthIsServedUnderTheContextPath() {
        Resp r = api.get("/health");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json().get("status").asText()).isEqualTo("UP");
    }
}
