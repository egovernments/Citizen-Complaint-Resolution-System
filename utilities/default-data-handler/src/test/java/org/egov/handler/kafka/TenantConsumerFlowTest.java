package org.egov.handler.kafka;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.serialization.Deserializer;
import org.apache.kafka.common.serialization.Serializer;
import org.egov.common.contract.request.RequestInfo;
import org.egov.handler.web.models.Email;
import org.egov.handler.web.models.EmailRequest;
import org.egov.support.Golden;
import org.egov.support.RecordingStubServer.Recorded;
import org.egov.support.StubbedContextTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.AbstractMessageListenerContainer;
import org.springframework.kafka.listener.MessageListenerContainer;

import java.io.FileNotFoundException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The create-tenant Kafka consumer: how the configured deserializer turns the wire bytes into the
 * listener's HashMap, how the listener container is wired, and the exact calls the listener
 * makes to egov services for a root tenant.
 */
class TenantConsumerFlowTest extends StubbedContextTestBase {

    private static final String TOPIC = "create-tenant";

    /** A create-tenant event as the tenant-management service publishes it. */
    private static final String EVENT = "{\"RequestInfo\":{\"apiId\":\"Rainmaker\",\"msgId\":\"k-1\",\"ts\":1700000000000,"
            + "\"userInfo\":{\"id\":5,\"uuid\":\"replaced-by-listener\"}},\"tenant\":{\"id\":\"t-1\",\"code\":\"%s\","
            + "\"name\":\"Kafka Tenant\",\"email\":\"admin@%s.org\",\"parentId\":null,\"isActive\":true,"
            + "\"additionalAttributes\":{\"region\":\"North\"},\"unknownField\":\"ignored\"}}";

    @Autowired
    private TenantConsumer tenantConsumer;

    @Autowired
    private ConsumerFactory<?, ?> consumerFactory;

    @Autowired
    private ProducerFactory<?, ?> producerFactory;

    @Autowired
    private KafkaListenerEndpointRegistry registry;

    @SuppressWarnings("unchecked")
    private Object deserializeWithTheConfiguredValueDeserializer(byte[] bytes, RecordHeaders headers) throws Exception {
        Map<String, Object> config = new HashMap<>(consumerFactory.getConfigurationProperties());
        Object configured = config.get("value.deserializer");
        Class<?> type = configured instanceof Class<?> c ? c : Class.forName(configured.toString());
        try (Deserializer<Object> deserializer = (Deserializer<Object>) type.getDeclaredConstructor().newInstance()) {
            deserializer.configure(config, false);
            return deserializer.deserialize(TOPIC, headers, bytes);
        }
    }

    @Test
    void consumerIsConfiguredWithTracersHashMapDeserializer_andIgnoresTypeHeaders() {
        Map<String, Object> config = consumerFactory.getConfigurationProperties();
        assertEquals("org.egov.tracer.kafka.deserializer.HashMapDeserializer", className(config.get("value.deserializer")));
        assertEquals("org.apache.kafka.common.serialization.StringDeserializer", className(config.get("key.deserializer")));
        assertEquals("TenantManagement", config.get("group.id"));
        assertEquals("false", String.valueOf(config.get("spring.json.use.type.headers")));
        assertEquals("org.egov.tracer.kafka.KafkaTemplateLoggingInterceptors", String.valueOf(config.get("interceptor.classes")));
        // kafka.consumer.config.auto_offset_reset=earliest in application.properties is not wired to
        // the consumer, so Kafka's own default (latest) applies.
        assertTrue(!config.containsKey("auto.offset.reset"), "auto.offset.reset is not set: " + config.get("auto.offset.reset"));
    }

    @Test
    void createTenantEventDeserialisesToAPlainHashMap_evenWithAForeignTypeHeader() throws Exception {
        RecordHeaders headers = new RecordHeaders();
        headers.add("__TypeId__", "com.example.NotOnTheClasspath".getBytes(StandardCharsets.UTF_8));
        Object value = deserializeWithTheConfiguredValueDeserializer(
                String.format(EVENT, "ddhdeser", "ddhdeser").getBytes(StandardCharsets.UTF_8), headers);

        assertInstanceOf(HashMap.class, value);
        Map<?, ?> map = (Map<?, ?>) value;
        assertEquals(Set.of("RequestInfo", "tenant"), map.keySet());
        Map<?, ?> requestInfo = (Map<?, ?>) map.get("RequestInfo");
        assertEquals(1700000000000L, ((Number) requestInfo.get("ts")).longValue());
        assertEquals(Long.class, requestInfo.get("ts").getClass(), "large numbers stay Long");
        assertEquals(Integer.class, ((Map<?, ?>) requestInfo.get("userInfo")).get("id").getClass(), "small numbers stay Integer");
        Map<?, ?> tenant = (Map<?, ?>) map.get("tenant");
        assertEquals("ddhdeser", tenant.get("code"));
        assertTrue(tenant.containsKey("parentId") && tenant.get("parentId") == null, "explicit null survives");
        assertEquals(Map.of("region", "North"), tenant.get("additionalAttributes"));
    }

    @Test
    void producerSerialisesWithSpringKafkasJsonSerializer() throws Exception {
        Map<String, Object> config = new HashMap<>(producerFactory.getConfigurationProperties());
        assertEquals("org.springframework.kafka.support.serializer.JsonSerializer", className(config.get("value.serializer")));
        assertEquals("all", String.valueOf(config.get("acks")));

        Object configured = config.get("value.serializer");
        Class<?> type = configured instanceof Class<?> c ? c : Class.forName(configured.toString());
        @SuppressWarnings("unchecked")
        Serializer<Object> serializer = (Serializer<Object>) type.getDeclaredConstructor().newInstance();
        serializer.configure(config, false);
        EmailRequest email = EmailRequest.builder()
                .requestInfo(RequestInfo.builder().apiId("Rainmaker").msgId("e-1").build())
                .email(Email.builder().emailTo(new LinkedHashSet<>(List.of("a@b.org"))).subject("Welcome").body("<b>hi</b>")
                        .tenantId("ddhmail").isHTML(true).build())
                .build();
        byte[] bytes = serializer.serialize("egov.core.notification.email", new RecordHeaders(), email);
        serializer.close();
        Golden.assertMatches("kafka-email-request", tree(new String(bytes, StandardCharsets.UTF_8)));
    }

    @Test
    void listenerContainerListensOnCreateTenant_withTracersErrorHandler() {
        Collection<MessageListenerContainer> containers = registry.getListenerContainers();
        assertEquals(1, containers.size());
        AbstractMessageListenerContainer<?, ?> container = (AbstractMessageListenerContainer<?, ?>) containers.iterator().next();
        assertArrayEquals(new String[]{TOPIC}, container.getContainerProperties().getTopics());
        assertEquals("TenantManagement", container.getGroupId());
        assertEquals("org.egov.tracer.KafkaConsumerErrorHandler", container.getCommonErrorHandler().getClass().getName());
    }

    /**
     * Pins the outbound calls for a root tenant, in order, and documents a defect present before
     * the upgrade: the listener then reads classpath:WelcomeEmail.HTML, which is not shipped, so
     * it throws and the record goes to the error handler. Nothing after that point (HRMS default
     * employees, Elasticsearch records) is ever reached.
     */
    @Test
    void rootTenantEvent_callsMdmsWorkflowTenantConfigUserAndOtp_thenFailsOnTheMissingWelcomeMail() throws Exception {
        String tenant = "ddhkafka";
        @SuppressWarnings("unchecked")
        HashMap<String, Object> record = (HashMap<String, Object>) deserializeWithTheConfiguredValueDeserializer(
                String.format(EVENT, tenant, tenant).getBytes(StandardCharsets.UTF_8), new RecordHeaders());

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> tenantConsumer.listen(record, TOPIC));
        assertInstanceOf(FileNotFoundException.class, thrown.getCause());
        assertTrue(thrown.getCause().getMessage().contains("WelcomeEmail.HTML"), thrown.getCause().getMessage());

        List<Recorded> calls = STUB.requests(r -> r.body().contains(tenant)
                || ("code=" + SCHED_TENANT).equals(r.query())
                || (r.path().equals("/mdms-v2/v2/_search") && r.body().contains("\"limit\":100")));
        List<String> sequence = new ArrayList<>();
        for (Recorded call : calls) {
            sequence.add(call.method() + " " + call.path() + (call.query() == null ? "" : "?" + call.query()));
        }
        assertEquals(List.of(
                "POST /mdms-v2/defaultdata/_create",
                "POST /mdms-v2/v2/_search",
                "POST /mdms-v2/defaultdata/_create",
                "POST /egov-workflow-v2/egov-wf/businessservice/_create",
                "POST /tenant-management/tenant/config/_search?code=" + SCHED_TENANT,
                "POST /user/users/_createnovalidate",
                "POST /user-otp/v1/_send"), sequence);

        String[] names = {"tenant-boundary-schema", "tenant-boundary-search", "default-mdms-data", "workflow-businessservice",
                "tenant-config-search", "root-user-create", "otp-send"};
        for (int i = 0; i < names.length; i++) {
            Golden.assertMatches("kafka-flow/" + (i + 1) + "-" + names[i], tree(calls.get(i)));
        }

        // The workflow body must carry no authoring-only notification fields at any depth.
        JsonNode workflow = tree(calls.get(3));
        assertTrue(!workflow.toString().contains("\"notifications\"") && !workflow.toString().contains("notificationTemplates"));
        ArrayNode services = (ArrayNode) workflow.get("BusinessServices");
        services.forEach(s -> assertEquals(tenant, s.get("tenantId").asText()));

        // No MDMS notification rows reach mdms-v2: MdmsV2Util.createMdmsData leaves a literal
        // {schemaCode} in its URL template, so RestTemplate refuses to expand it (see OutboundJsonContractTest).
        assertTrue(STUB.requests(r -> r.body().contains(tenant)
                && (r.path().contains("NotificationRouting") || r.path().contains("NotificationTemplate"))).isEmpty());
    }

    private static String className(Object configured) {
        return configured instanceof Class<?> c ? c.getName() : String.valueOf(configured);
    }
}
