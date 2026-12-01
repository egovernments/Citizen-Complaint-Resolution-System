package org.egov.novubridge.boot;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.egov.novubridge.NovuBridgeApp;
import org.egov.novubridge.service.NovuClient;
import org.egov.novubridge.service.PreferenceServiceClient;
import org.egov.novubridge.service.policy.ChannelPolicyClient;
import org.egov.novubridge.service.resolution.LocalizationProvider;
import org.egov.novubridge.service.resolution.digit.DigitUserSearch;
import org.egov.novubridge.web.models.Contact;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.RequestMatcher;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

/**
 * The calls this service makes to Novu and to the egov services, captured byte for byte at the
 * HTTP client: URL, method, headers and JSON body (RequestInfo included), written by the real
 * {@code restTemplate} bean and its real message converters. Expected bodies live under
 * {@code src/test/resources/boot/outbound/}. Like {@link BootContextTestSupport}, only APIs that are
 * the same in Spring Boot 3 and 4.
 */
@SpringBootTest(classes = NovuBridgeApp.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.kafka.bootstrap-servers=127.0.0.1:9",
                "spring.kafka.listener.auto-startup=false",
                "spring.flyway.enabled=false",
                "spring.datasource.url=jdbc:postgresql://127.0.0.1:9/none",
                "management.health.db.enabled=false",
                "novu.bridge.dispatch.log.enabled=false",
                "NOVU_BASE_URL=http://novu.stub",
                "NOVU_API_KEY=nb-test-key",
                "NOVU_BRIDGE_PREFERENCE_ENABLED=true",
                "NOVU_BRIDGE_PREFERENCE_HOST=http://pref.stub/user-preference",
                "NOVU_BRIDGE_MDMS_HOST=http://mdms.stub",
                "NOVU_BRIDGE_USER_HOST=http://user.stub",
                "NOVU_BRIDGE_LOCALIZATION_HOST=http://loc.stub",
                "NOVU_BRIDGE_CHANNEL_POLICY_ENABLED=true",
                "NOVU_BRIDGE_PROXY_AUTH_ENABLED=true",
                "NOVU_BRIDGE_INTERNAL_USER_UUID=internal-user-uuid",
                "NOVU_BRIDGE_CORE_SMS_DEFAULT_TENANT=ke"
        })
@DirtiesContext
class OutboundHttpContractTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    ApplicationContext context;

    private MockRestServiceServer server;
    private final Map<String, MockClientHttpRequest> captured = new ConcurrentHashMap<>();

    @BeforeEach
    void bind() {
        server = MockRestServiceServer.bindTo(context.getBean("restTemplate", RestTemplate.class)).build();
        captured.clear();
    }

    @AfterEach
    void verify() {
        server.verify();
    }

    private RequestMatcher capture(String name) {
        return request -> captured.put(name, (MockClientHttpRequest) request);
    }

    private String body(String name) {
        MockClientHttpRequest request = captured.get(name);
        assertTrue(request != null, "no request captured as " + name);
        return request.getBodyAsString(StandardCharsets.UTF_8);
    }

    private String header(String name, String header) {
        return captured.get(name).getHeaders().getFirst(header);
    }

    private void assertJsonRequest(String name, String expectedResource) throws Exception {
        assertEquals(JSON.readTree(BootContextTestSupport.resource(expectedResource)), JSON.readTree(body(name)), body(name));
        assertEquals("application/json", header(name, "Content-Type"));
        String accept = header(name, "Accept");
        assertTrue(accept != null && accept.contains("application/json"), "Accept: " + accept);
    }

    @Test
    void novu_identifyThenTrigger() throws Exception {
        server.expect(requestTo("http://novu.stub/v1/subscribers")).andExpect(method(HttpMethod.POST))
                .andExpect(capture("identify"))
                .andRespond(withStatus(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"data\":{\"subscriberId\":\"ke.bomet:u1:SMS\"}}"));
        server.expect(requestTo("http://novu.stub/v1/events/trigger")).andExpect(method(HttpMethod.POST))
                .andExpect(capture("trigger"))
                .andRespond(withStatus(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"data\":{\"acknowledged\":true,\"status\":\"processed\",\"transactionId\":\"txn-1\"}}"));

        Contact contact = Contact.builder().userId("u1").type("CITIZEN").name("Jane Wanjiru Doe")
                .phone("+254712345678").locale("en_IN").build();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("complaintNo", "PGR-1");
        data.put("attempt", 2);
        data.put("closedAt", null);
        NovuClient.NovuResponse response = context.getBean(NovuClient.class).identifyThenTrigger(
                "ke.bomet:u1", contact, "SMS", "Hello Jane", null, "txn-1", data, null, null, null);

        assertEquals(201, response.getStatusCode());
        assertEquals(Map.of("acknowledged", true, "status", "processed", "transactionId", "txn-1"),
                response.getResponse().get("data"));
        assertJsonRequest("identify", "/boot/outbound/novu-identify.json");
        assertJsonRequest("trigger", "/boot/outbound/novu-trigger.json");
        assertEquals("ApiKey nb-test-key", header("identify", "Authorization"));
        assertEquals("ApiKey nb-test-key", header("trigger", "Authorization"));
    }

    @Test
    void novu_errorStatus_becomesTheTriggerFailure() {
        server.expect(requestTo("http://novu.stub/v1/events/trigger"))
                .andRespond(withStatus(HttpStatus.valueOf(422)).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"message\":\"workflow not found\"}"));
        org.egov.tracer.model.CustomException e = org.junit.jupiter.api.Assertions.assertThrows(
                org.egov.tracer.model.CustomException.class,
                () -> context.getBean(NovuClient.class).trigger("complaints-sms", "s1", "+254712345678", null,
                        Map.of("body", "x"), "txn-2", null));
        assertEquals("NB_NOVU_TRIGGER_FAILED", e.getCode());
        assertTrue(e.getMessage().startsWith("Failed triggering Novu event: 422"), e.getMessage());
        assertTrue(e.getMessage().contains("workflow not found"), "Novu's answer is kept for the ledger: " + e.getMessage());
    }

    @Test
    void preferenceService_consentSearch() throws Exception {
        server.expect(requestTo("http://pref.stub/user-preference/v1/_search")).andExpect(method(HttpMethod.POST))
                .andExpect(capture("pref"))
                .andRespond(withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"preferences\":[{\"payload\":{\"consent\":{\"SMS\":{\"status\":\"GRANTED\","
                                + "\"scope\":\"GLOBAL\",\"tenantId\":\"ke\"}}}}]}"));
        assertTrue(context.getBean(PreferenceServiceClient.class)
                .isChannelAllowed("ke.bomet", "u1", "+254712345678", "SMS"));
        assertJsonRequest("pref", "/boot/outbound/preference-search.json");
    }

    @Test
    void mdms_channelPolicySearch() throws Exception {
        server.expect(requestTo("http://mdms.stub/mdms-v2/v2/_search")).andExpect(method(HttpMethod.POST))
                .andExpect(capture("mdms"))
                .andRespond(withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"mdms\":[{\"isActive\":true,\"data\":{\"code\":\"SMS\",\"enabled\":true,"
                                + "\"provider\":\"twilio-sms\"}},{\"isActive\":true,\"data\":{\"code\":\"EMAIL\","
                                + "\"enabled\":false}}]}"));
        ChannelPolicyClient policy = context.getBean(ChannelPolicyClient.class);
        assertTrue(policy.isEnabled("mdmsstate.city", "SMS"));
        assertFalse(policy.isEnabled("mdmsstate.city", "EMAIL"));
        assertEquals("twilio-sms", policy.provider("mdmsstate.city", "SMS"), "one read, then the cache");
        assertJsonRequest("mdms", "/boot/outbound/mdms-channel-search.json");
    }

    /** egov-user {@code _search} as the internal microservice user: the RequestInfo POJO on the wire. */
    @Test
    void egovUser_searchCarriesTheInternalRequestInfo() throws Exception {
        server.expect(requestTo("http://user.stub/user/_search")).andExpect(method(HttpMethod.POST))
                .andExpect(capture("user"))
                .andRespond(withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"user\":[{\"uuid\":\"u1\",\"mobileNumber\":\"712345678\",\"countryCode\":\"+254\","
                                + "\"name\":\"Jane\",\"unknown\":{\"x\":1}}]}"));
        Map<String, Object> criteria = new LinkedHashMap<>();
        criteria.put("uuid", List.of("u1"));
        criteria.put("userType", "CITIZEN");
        List<Map<String, Object>> users = context.getBean(DigitUserSearch.class).search(criteria, "ke.bomet", null);
        assertEquals(1, users.size());
        assertEquals("+254712345678", DigitUserSearch.toRecipient(users.get(0), "CITIZEN").phone());
        assertJsonRequest("user", "/boot/outbound/user-search.json");
    }

    @Test
    void localization_searchByQueryParameters_withAnEmptyRequestInfo() throws Exception {
        server.expect(requestTo("http://loc.stub/localization/messages/v1/_search?locale=en_IN&tenantId=locstate&module=rainmaker-pgr"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(capture("loc"))
                .andRespond(withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"messages\":[{\"code\":\"CS_X\",\"message\":\"Streetlight\",\"module\":\"rainmaker-pgr\","
                                + "\"locale\":\"en_IN\"}]}"));
        assertEquals("Streetlight", context.getBean(LocalizationProvider.class)
                .message("locstate.city", "en_IN", List.of("rainmaker-pgr"), "CS_X", null));
        assertJsonRequest("loc", "/boot/outbound/localization-search.json");
    }

    /** The configurator gate, end to end: the token is introspected at egov-user, then MVC answers. */
    @Test
    void proxyAuth_introspectsTheTokenAtEgovUser_overRealHttp() throws Exception {
        server.expect(requestTo("http://user.stub/user/_details?access_token=tok-employee-1"))
                .andExpect(method(HttpMethod.POST)).andExpect(capture("details"))
                .andRespond(withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"type\":\"EMPLOYEE\",\"tenantId\":\"ke.bomet\",\"roles\":[{\"code\":\"EMPLOYEE\","
                                + "\"tenantId\":\"ke.bomet\"}]}"));
        server.expect(requestTo("http://user.stub/user/_details?access_token=tok-citizen-1"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"type\":\"CITIZEN\",\"roles\":[{\"code\":\"CITIZEN\",\"tenantId\":\"ke\"}]}"));

        HttpResponse<String> anonymous = call("/novu-bridge/novu-adapter/v1/providers/catalog", null);
        assertEquals(401, anonymous.statusCode());
        assertEquals("{\"error\":\"missing bearer token\"}", anonymous.body());

        HttpResponse<String> employee = call("/novu-bridge/novu-adapter/v1/providers/catalog", "tok-employee-1");
        assertEquals(200, employee.statusCode(), employee.body());
        assertTrue(JSON.readTree(employee.body()).path("data").isArray(), employee.body());
        assertEquals("{}", body("details"));
        assertEquals("application/json", header("details", "Content-Type"));

        HttpResponse<String> citizen = call("/novu-bridge/novu-adapter/v1/providers/catalog", "tok-citizen-1");
        assertEquals(403, citizen.statusCode());
        assertEquals("{\"error\":\"insufficient role\"}", citizen.body());
    }

    private HttpResponse<String> call(String path, String token) throws Exception {
        int port = context.getEnvironment().getProperty("local.server.port", Integer.class);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(20)).GET();
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
}
