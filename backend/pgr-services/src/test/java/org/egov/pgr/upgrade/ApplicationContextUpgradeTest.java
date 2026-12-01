package org.egov.pgr.upgrade;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.egov.common.contract.request.RequestInfo;
import org.egov.common.contract.request.Role;
import org.egov.common.contract.request.User;
import org.egov.pgr.config.PGRConfiguration;
import org.egov.pgr.repository.IdGenRepository;
import org.egov.pgr.web.models.Idgen.IdGenerationResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.skyscreamer.jsonassert.JSONAssert;
import org.skyscreamer.jsonassert.JSONCompareMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.AbstractJackson2HttpMessageConverter;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.scheduling.config.CronTask;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.scheduling.config.Task;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Boots the whole application (real Tomcat on a random port, no database or broker needed) and
 * pins the wiring a Spring Boot / Spring Framework / Jackson / Java upgrade is most likely to
 * break: the tracer library's RestTemplate and filter, the MVC JSON converter and error bodies,
 * the Kafka listener and serializer wiring, the scheduled jobs and property binding.
 *
 * <p>Outbound HTTP goes to a JDK {@link HttpServer} on a random port, so the real RestTemplate
 * stack (request factory, buffering, tracer interceptor, message converters) is exercised.
 *
 * <p>Uses only APIs that exist unchanged in Boot 3.2 and Boot 4.2, so the same file runs before
 * and after the migration.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=false",
        "spring.kafka.listener.auto-startup=false",
        "spring.kafka.bootstrap-servers=127.0.0.1:1",
        // Unreachable database: fail fast instead of Hikari's 30 s default.
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:1/none",
        "spring.datasource.hikari.connection-timeout=250",
        "pgr.onboarding.runner.enabled=false",
        "pgr.dashboard.refresh.enabled=false",
        "pgr.visibility.enabled=true",
        "management.health.db.enabled=false"
})
class ApplicationContextUpgradeTest {

    private static final HttpServer DOWNSTREAM;
    private static final Map<String, Captured> CAPTURED = new ConcurrentHashMap<>();

    record Captured(String method, String path, String query, Map<String, List<String>> headers, String body) {
        String header(String name) {
            List<String> values = headerValues(name);
            return values.isEmpty() ? null : values.get(0);
        }

        List<String> headerValues(String name) {
            for (Map.Entry<String, List<String>> e : headers.entrySet())
                if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) return e.getValue();
            return List.of();
        }
    }

    static {
        try {
            DOWNSTREAM = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        DOWNSTREAM.createContext("/", exchange -> {
            byte[] requestBody;
            try (InputStream in = exchange.getRequestBody()) {
                requestBody = in.readAllBytes();
            }
            String path = exchange.getRequestURI().getPath();
            CAPTURED.put(path, new Captured(exchange.getRequestMethod(), path, exchange.getRequestURI().getQuery(),
                    new HashMap<>(exchange.getRequestHeaders()), new String(requestBody, StandardCharsets.UTF_8)));
            String response;
            if (path.endsWith("/egov-idgen/id/_generate")) {
                response = "{\"ResponseInfo\":{\"apiId\":\"Rainmaker\",\"status\":\"successful\"},"
                        + "\"idResponses\":[{\"id\":\"PG-PGR-T-0001\"},{\"id\":\"PG-PGR-T-0002\"}],"
                        + "\"fieldTheClientDoesNotKnow\":{\"nested\":[1,2,3]}}";
            } else if (path.endsWith("/egov-hrms/employees/_search")) {
                response = "{\"Employees\":[{\"uuid\":\"emp-1\",\"tenantId\":\"pg.citya\",\"isActive\":true,"
                        + "\"assignments\":[{\"department\":\"DEPT_1\",\"isCurrentAssignment\":true,\"reportingTo\":\"boss-1\"},"
                        + "{\"department\":\"DEPT_OLD\",\"isCurrentAssignment\":false}],"
                        + "\"jurisdictions\":[{\"hierarchy\":\"ADMIN\",\"boundaryType\":\"City\",\"boundary\":\"pg.citya\",\"isActive\":true}],"
                        + "\"unknown\":{\"x\":1}}]}";
            } else {
                response = "{}";
            }
            byte[] out = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        DOWNSTREAM.start();
    }

    @DynamicPropertySource
    static void downstream(DynamicPropertyRegistry registry) {
        String base = "http://127.0.0.1:" + DOWNSTREAM.getAddress().getPort();
        registry.add("egov.idgen.host", () -> base + "/");
        registry.add("egov.hrms.host", () -> base);
        registry.add("egov.mdms.host", () -> base);
        registry.add("egov.user.host", () -> base);
        registry.add("egov.workflow.host", () -> base);
    }

    @AfterAll
    static void stop() {
        DOWNSTREAM.stop(0);
    }

    @Autowired private ApplicationContext context;
    @Autowired private Environment environment;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private RestTemplate restTemplate;
    @Autowired private IdGenRepository idGenRepository;
    @Autowired private PGRConfiguration config;
    @Autowired private RequestMappingHandlerAdapter handlerAdapter;
    @Autowired private KafkaListenerEndpointRegistry kafkaListeners;
    @Autowired private ConsumerFactory<?, ?> consumerFactory;
    @Autowired private ProducerFactory<?, ?> producerFactory;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeEach
    void reset() {
        CAPTURED.clear();
    }

    // ------------------------------------------------------------------ outbound HTTP (tracer RestTemplate)

    /** What tracer's RestTemplateLoggingInterceptor does to every outbound call. */
    @Test
    void sharedRestTemplateIsTracersAndAddsTheTracerHeadersFromTheMdc() {
        assertSame(restTemplate, context.getBean("logAwareRestTemplate"),
                "pgr's RestTemplate must be the tracer's logAwareRestTemplate bean");
        String base = "http://127.0.0.1:" + DOWNSTREAM.getAddress().getPort();
        org.slf4j.MDC.put("CORRELATION_ID", "corr-123");
        org.slf4j.MDC.put("TENANTID", "pg.citya");
        try {
            restTemplate.postForObject(base + "/tracer-headers", Map.of("a", 1), String.class);
            org.springframework.http.HttpHeaders explicit = new org.springframework.http.HttpHeaders();
            explicit.add("tenantId", "explicit.tenant");
            restTemplate.exchange(base + "/tracer-headers-explicit", org.springframework.http.HttpMethod.POST,
                    new org.springframework.http.HttpEntity<>(Map.of("a", 1), explicit), String.class);
        } finally {
            org.slf4j.MDC.remove("CORRELATION_ID");
            org.slf4j.MDC.remove("TENANTID");
        }
        Captured call = CAPTURED.get("/tracer-headers");
        assertEquals(List.of("corr-123"), call.headerValues("x-correlation-id"));
        assertEquals(List.of("pg.citya"), call.headerValues("tenantId"));
        // a tenantId the caller set is kept and not doubled
        assertEquals(List.of("explicit.tenant"), CAPTURED.get("/tracer-headers-explicit").headerValues("tenantId"));
    }

    @Test
    void idgenCallSendsTheEgovContractAndReadsAResponseWithUnknownFields() throws Exception {
        IdGenerationResponse response = idGenRepository.getId(requestInfo(), "pg.citya",
                "pgr.servicerequestid", "PB-PGR-[cy:yyyy-MM-dd]-[SEQ_EG_PGR_ID]", 2);

        assertEquals(List.of("PG-PGR-T-0001", "PG-PGR-T-0002"),
                response.getIdResponses().stream().map(r -> r.getId()).collect(Collectors.toList()));
        // The RestTemplate converts with its own (case-sensitive) mapper, not pgr's case-insensitive
        // one, so idgen's "ResponseInfo" does not bind to the unannotated responseInfo field.
        assertNull(response.getResponseInfo());

        Captured call = CAPTURED.get("/egov-idgen/id/_generate");
        assertNotNull(call, "no request reached the idgen stub: " + CAPTURED.keySet());
        assertEquals("POST", call.method());
        assertTrue(call.header("Content-Type").startsWith("application/json"), call.headers().toString());
        assertTrue(call.header("Accept").contains("application/json"), call.headers().toString());
        // tracer buffers the body: a fixed Content-Length, never chunked
        assertEquals(String.valueOf(call.body().getBytes(StandardCharsets.UTF_8).length), call.header("Content-Length"));
        assertNull(call.header("Transfer-Encoding"), call.headers().toString());
        assertNotNull(call.header("x-correlation-id"), "tracer interceptor did not add x-correlation-id: " + call.headers());
        dump("idgen-request", call.body());
        JSONAssert.assertEquals(resource("upgrade/idgen-request.json"), call.body(), JSONCompareMode.STRICT);
    }

    @Test
    void restTemplateReadsJackson2JsonNodeResponses() {
        String base = "http://127.0.0.1:" + DOWNSTREAM.getAddress().getPort();
        JsonNode node = restTemplate.postForObject(base + "/egov-hrms/employees/_search?tenantId=pg.citya",
                Map.of("RequestInfo", requestInfo()), JsonNode.class);
        assertNotNull(node);
        assertEquals("DEPT_1", node.path("Employees").path(0).path("assignments").path(0).path("department").asText());
        assertEquals(1, node.path("Employees").path(0).path("unknown").path("x").asInt());
    }

    // ------------------------------------------------------------------ inbound HTTP (MVC converter + tracer advice)

    @Test
    void mvcConvertsJsonWithTheApplicationObjectMapper() {
        // the converter MVC picks for an application/json @RequestBody is the first that can read it
        List<HttpMessageConverter<?>> json = handlerAdapter.getMessageConverters().stream()
                .filter(c -> c.canRead(org.egov.pgr.web.models.ServiceRequest.class, MediaType.APPLICATION_JSON))
                .collect(Collectors.toList());
        assertFalse(json.isEmpty(), "no JSON converter: " + handlerAdapter.getMessageConverters());
        HttpMessageConverter<?> first = json.get(0);
        assertTrue(first instanceof AbstractJackson2HttpMessageConverter,
                "first JSON converter must be Jackson 2 (com.fasterxml), was " + first.getClass().getName());
        assertSame(objectMapper, ((AbstractJackson2HttpMessageConverter) first).getObjectMapper(),
                "MVC must use pgr's ObjectMapper bean (case-insensitive keys, unknown fields ignored)");
    }

    @Test
    void requestBodyKeysAreCaseInsensitiveAndUnknownFieldsAreIgnored() throws Exception {
        String body = "{\"requestinfo\":" + objectMapper.writeValueAsString(requestInfo()).replace("\"userInfo\"", "\"USERINFO\"")
                + ",\"aFieldNoModelHas\":{\"a\":1}}";
        HttpResponse<String> response = post("/v2/employee/_context?tenantId=pg.citya", body, "application/json");
        assertEquals(200, response.statusCode(), response.body());
        dump("employee-context-response", response.body());
        JSONAssert.assertEquals(resource("upgrade/employee-context-response.json"), response.body(), JSONCompareMode.STRICT);
        Captured hrms = CAPTURED.get("/egov-hrms/employees/_search");
        assertNotNull(hrms);
        assertEquals("tenantId=pg.citya&uuids=emp-1&offset=0&limit=1", hrms.query());
    }

    @Test
    void malformedJsonGivesTracerJsonMappingError() throws Exception {
        HttpResponse<String> response = post("/v2/request/_create", "{\"RequestInfo\": {\"apiId\": ", "application/json");
        assertEquals(400, response.statusCode());
        JSONAssert.assertEquals("{\"ResponseInfo\":null,\"Errors\":[{\"id\":null,\"parentId\":null,"
                + "\"code\":\"JsonMappingException\",\"message\":\"Failed to deserialize certain JSON fields\","
                + "\"description\":null,\"params\":null}]}", response.body(), JSONCompareMode.STRICT);
    }

    @Test
    void beanValidationFailureGivesFieldCodedErrors() throws Exception {
        String body = "{\"RequestInfo\":" + objectMapper.writeValueAsString(requestInfo())
                + ",\"service\":{\"serviceCode\":\"X\",\"source\":\"web\",\"rating\":9,"
                + "\"description\":\"<script>x</script>\",\"address\":{\"locality\":{\"code\":\"L\"}}}}";
        HttpResponse<String> response = post("/v2/request/_create", body, "application/json");
        assertEquals(400, response.statusCode(), response.body());
        JsonNode errors = objectMapper.readTree(response.body()).path("Errors");
        Map<String, String> byCode = new HashMap<>();
        errors.forEach(e -> byCode.put(e.path("code").asText(), e.path("message").asText()));
        assertEquals(Map.of(
                "NotNull.serviceRequest.service.tenantId", "must not be null",
                "Max.serviceRequest.service.rating", "must be less than or equal to 5",
                "SafeHtml.serviceRequest.service.description", "Value contains unsafe HTML content"), byCode);
    }

    @Test
    void unsupportedMediaTypeAndTypeMismatchKeepTheirErrorShape() throws Exception {
        HttpResponse<String> media = post("/v2/request/_create", "x", "text/plain");
        assertEquals(400, media.statusCode());
        JSONAssert.assertEquals("{\"ResponseInfo\":null,\"Errors\":[{\"id\":\"UnsupportedMediaType\",\"parentId\":null,"
                + "\"code\":\"An unsupported media Type was used - text/plain\",\"message\":null,\"description\":null,"
                + "\"params\":null}]}", media.body(), JSONCompareMode.STRICT);

        HttpResponse<String> mismatch = post("/v2/request/_count?tenantId=pg.citya&limit=abc",
                "{\"RequestInfo\":" + objectMapper.writeValueAsString(requestInfo()) + "}", "application/json");
        assertEquals(400, mismatch.statusCode());
        assertEquals("typeMismatch.requestSearchCriteria.limit",
                objectMapper.readTree(mismatch.body()).path("Errors").path(0).path("code").asText(), mismatch.body());
    }

    // ------------------------------------------------------------------ Kafka wiring

    @Test
    void kafkaListenersAreRegisteredForEveryConsumer() {
        Set<String> topics = new java.util.TreeSet<>();
        List<String> patterns = new ArrayList<>();
        for (MessageListenerContainer container : kafkaListeners.getListenerContainers()) {
            String[] t = container.getContainerProperties().getTopics();
            if (t != null) Collections.addAll(topics, t);
            if (container.getContainerProperties().getTopicPattern() != null)
                patterns.add(container.getContainerProperties().getTopicPattern().pattern());
            assertEquals("egov-pgr-services", container.getGroupId());
        }
        assertTrue(topics.containsAll(Set.of("save-hrms-employee", "update-hrms-employee")), "topics " + topics);
        assertEquals(List.of("((^[a-zA-Z]+-)?save-pgr-request|(^[a-zA-Z]+-)?update-pgr-request)"), patterns);
        java.util.regex.Pattern notification = java.util.regex.Pattern.compile(patterns.get(0));
        assertTrue(notification.matcher("save-pgr-request").matches());
        assertTrue(notification.matcher("pb-update-pgr-request").matches());
    }

    @Test
    void kafkaSerializersComeFromTheProperties() {
        Map<String, Object> consumer = consumerFactory.getConfigurationProperties();
        assertEquals("org.egov.tracer.kafka.deserializer.HashMapDeserializer", className(consumer.get("value.deserializer")));
        assertEquals("org.apache.kafka.common.serialization.StringDeserializer", className(consumer.get("key.deserializer")));
        assertEquals("egov-pgr-services", consumer.get("group.id"));
        assertEquals("false", String.valueOf(consumer.get("spring.json.use.type.headers")));

        Map<String, Object> producer = producerFactory.getConfigurationProperties();
        assertEquals("org.springframework.kafka.support.serializer.JsonSerializer", className(producer.get("value.serializer")));
        assertEquals("org.apache.kafka.common.serialization.StringSerializer", className(producer.get("key.serializer")));
    }

    // ------------------------------------------------------------------ scheduling + property binding

    @Test
    void scheduledJobsAreRegisteredWithTheirTriggers() {
        Map<String, Task> tasks = new HashMap<>();
        for (ScheduledTaskHolder holder : context.getBeansOfType(ScheduledTaskHolder.class).values())
            for (ScheduledTask scheduled : holder.getScheduledTasks())
                tasks.put(scheduled.getTask().getRunnable().toString(), scheduled.getTask());

        Task dashboard = tasks.get("org.egov.pgr.service.DashboardRefreshScheduler.refreshMaterializedViews");
        assertTrue(dashboard instanceof FixedDelayTask, "dashboard refresh task: " + tasks.keySet());
        assertEquals(Duration.ofMillis(300000), ((FixedDelayTask) dashboard).getIntervalDuration());

        Task escalation = tasks.get("org.egov.pgr.service.EscalationScheduler.scanAndEscalate");
        assertTrue(escalation instanceof FixedDelayTask, "escalation task: " + tasks.keySet());
        assertEquals(Duration.ofMillis(300000), ((FixedDelayTask) escalation).getIntervalDuration());

        Task rebuild = tasks.get("org.egov.pgr.service.HrmsProjectionService.scheduledRebuild");
        assertTrue(rebuild instanceof CronTask, "hrms rebuild task: " + tasks.keySet());
        assertEquals("0 45 2 * * *", ((CronTask) rebuild).getExpression());
    }

    @Test
    void propertiesBindIntoPgrConfiguration() {
        assertEquals(List.of("PGR"), config.getBusinessServiceList());
        assertEquals(259200000L, config.getComplainMaxIdleTime());
        assertEquals(200, config.getMaxLimit());
        assertEquals(Boolean.TRUE, config.getIsWorkflowEnabled());
        assertEquals(List.of("PGR_LME"), config.getEmployeeContextResolverRoleCodes());
        assertEquals(List.of("PGR_ADMIN", "SUPERUSER", "MDMS_ADMIN", "HRMS_ADMIN", "STADMIN", "SUPERVISOR", "PGR_SUPERVISOR"),
                config.getEmployeeContextAdminRoleCodes());
        assertEquals("save-pgr-request", config.getCreateTopic());
        assertEquals("/pgr-services", environment.getProperty("server.servlet.context-path"));
        assertEquals("UTC", java.util.TimeZone.getDefault().getID(), "PGRConfiguration sets the JVM default zone from app.timezone");
    }

    // ------------------------------------------------------------------ helpers

    private static String className(Object value) {
        return value instanceof Class<?> c ? c.getName() : String.valueOf(value);
    }

    private HttpResponse<String> post(String path, String body, String contentType) throws Exception {
        String port = environment.getProperty("local.server.port");
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/pgr-services" + path))
                .header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .timeout(Duration.ofSeconds(20))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    /** With -Dupgrade.dump=true, writes an actual payload to target/upgrade-actual/ for inspection. */
    static void dump(String name, String json) throws IOException {
        if (!Boolean.getBoolean("upgrade.dump")) return;
        java.nio.file.Path dir = java.nio.file.Path.of("target", "upgrade-actual");
        java.nio.file.Files.createDirectories(dir);
        java.nio.file.Files.writeString(dir.resolve(name + ".json"), json);
    }

    static RequestInfo requestInfo() {
        User user = User.builder().id(7L).uuid("emp-1").userName("EMP-1").name("Employee One").type("EMPLOYEE")
                .tenantId("pg.citya")
                .roles(List.of(Role.builder().code("PGR_LME").name("Last Mile Employee").tenantId("pg.citya").build()))
                .build();
        return RequestInfo.builder().apiId("Rainmaker").ver("1.0").ts(1764560000000L).msgId("m-1|en_IN")
                .authToken("token-1").userInfo(user).build();
    }

    static String resource(String name) throws IOException {
        try (InputStream in = ApplicationContextUpgradeTest.class.getClassLoader().getResourceAsStream(name)) {
            assertNotNull(in, "missing test resource " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
