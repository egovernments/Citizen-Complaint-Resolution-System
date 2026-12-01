package org.egov.novubridge.boot;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.errors.SerializationException;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.serialization.Deserializer;
import org.apache.kafka.common.serialization.Serializer;
import org.egov.novubridge.config.NovuBridgeConfiguration;
import org.egov.novubridge.consumer.CoreSmsConsumer;
import org.egov.novubridge.consumer.DomainEventConsumer;
import org.egov.novubridge.producer.Producer;
import org.egov.novubridge.service.DispatchPipelineService;
import org.egov.novubridge.service.thin.ThinEventPipelineService;
import org.egov.novubridge.web.models.NotificationEvent;
import org.egov.novubridge.web.models.ThinEvent;
import org.egov.tracer.KafkaConsumerErrorHandler;
import org.egov.tracer.kafka.CustomKafkaTemplate;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.AbstractMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a Spring Boot / spring-kafka / Jackson upgrade can change without one line of this service
 * changing: the context still boots with the egov {@code tracer} library; the Jackson 2
 * {@link ObjectMapper} bean keeps Boot's settings; the consumer and producer are configured as
 * {@code application.properties} and {@code tracer.properties} say; the listener containers keep
 * their topics, group, ack mode and the per-listener offset override; tracer's error handler is the
 * one in force; and the Kafka (de)serializers produce and accept the same bytes.
 */
class BootContextWiringTest extends BootContextTestSupport {

    // ---------------------------------------------------------------- context and Jackson

    @Test
    void contextBoots_withTheBeansTheConsumersNeed() {
        assertNotNull(context.getBean(DomainEventConsumer.class));
        // The core-SMS listener is @ConditionalOnProperty(..., matchIfMissing = true).
        assertNotNull(context.getBean(CoreSmsConsumer.class));
        assertNotNull(context.getBean(Producer.class));
        assertNotNull(context.getBean(CustomKafkaTemplate.class));
        assertNotNull(context.getBean(KafkaConsumerErrorHandler.class));
        assertTrue(context.containsBean("restTemplate"), "the service's own RestTemplate");
    }

    @Test
    void objectMapperBean_isJackson2_withBootsDefaults() throws Exception {
        ObjectMapper mapper = context.getBean(ObjectMapper.class);
        assertFalse(mapper.isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES),
                "an event with a field this version does not know must still bind");
        assertFalse(mapper.isEnabled(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS));
        assertFalse(mapper.isEnabled(MapperFeature.DEFAULT_VIEW_INCLUSION));
        assertEquals("\"2026-01-02T03:04:05Z\"", mapper.writeValueAsString(Instant.parse("2026-01-02T03:04:05Z")),
                "java.time is registered and written ISO-8601");
        Map<String, Object> withNull = new LinkedHashMap<>();
        withNull.put("a", null);
        withNull.put("b", 1);
        assertEquals("{\"a\":null,\"b\":1}", mapper.writeValueAsString(withNull), "nulls are written");
    }

    /** The consumer binds each record with this mapper ({@code DomainEventConsumer#listen}). */
    @Test
    void recordBinding_ignoresUnknownFields_andKeepsValueTypes() throws Exception {
        ObjectMapper mapper = context.getBean(ObjectMapper.class);
        Map<String, Object> record = JSON.readValue(resource("/boot/envelope-with-unknown-fields.json"),
                JSON.getTypeFactory().constructMapType(HashMap.class, String.class, Object.class));

        NotificationEvent event = mapper.convertValue(record, NotificationEvent.class);
        assertEquals("ke.bomet", event.getTenantId());
        assertEquals("+254712345678", event.getContact().getPhone());
        assertNull(event.getContact().getEmail());
        assertEquals("PGR-2026-000123", event.getData().get("complaintNo"));
        assertEquals(3, event.getData().get("attempt"));
        assertEquals(4_102_444_800_000L, event.getData().get("dueAt"));
        assertEquals(2.5, event.getData().get("weight"));
        assertEquals(Boolean.TRUE, event.getData().get("escalated"));
        assertTrue(event.getData().containsKey("closedAt") && event.getData().get("closedAt") == null);
        assertEquals(List.of("a", "b"), event.getData().get("tags"));
        assertEquals("Ñairobi – 東京", event.getData().get("ward"));

        Map<String, Object> thinRecord = JSON.readValue(resource("/contract/examples/thin/01-pgr-apply.json"),
                JSON.getTypeFactory().constructMapType(HashMap.class, String.class, Object.class));
        thinRecord.put("someFutureField", Map.of("x", 1));
        ThinEvent thin = mapper.convertValue(thinRecord, ThinEvent.class);
        assertEquals("THIN", thin.getKind());
        assertEquals("Amina Chebet", thin.getActors().get("citizen").getName());
        assertEquals(List.of("COMPLAINT_HIERARCHY.StreetLight", "pgr.complaint.category.StreetLight"),
                thin.getLocalized().get("complaint_type"));
    }

    @Test
    void properties_bindFromEnvironmentStylePlaceholders() {
        NovuBridgeConfiguration config = context.getBean(NovuBridgeConfiguration.class);
        assertEquals(List.of("SMS", " EMAIL"), config.getChannelsEnabled(), "split on ',' only, untrimmed");
        assertTrue(config.isChannelEnabled("email"));
        assertFalse(config.isChannelEnabled("WHATSAPP"));
        assertEquals(List.of("COMPLAINTS_WORKFLOW_TRANSITIONED", "CORE_SMS", "WORKSPACE_TRIAL"), config.getEventTypes());
        assertEquals("ke", config.getCoreSmsDefaultTenant());
        assertEquals(List.of("ke", "pg", "mz"), new ArrayList<>(config.providerAdminStateTenants()));
        assertEquals(250, config.getNotificationRecipientCap());
        assertEquals(1234L, config.getChannelPolicyCacheTtlMs());
        assertEquals("novu-bridge.dlq", config.getDlqTopic());
        assertEquals(List.of("rainmaker-pgr", "rainmaker-common"), config.getLocalizationModules());
        assertEquals(Boolean.FALSE, config.getProxyAuthEnabled());
        assertEquals("complaints-sms", config.getNovuWorkflowId("sms"));
    }

    // ---------------------------------------------------------------- HTTP message converters

    /**
     * Jackson 2 stays the JSON converter on both sides of the wire: Spring MVC (with Boot's mapper,
     * the one the tests above pin) and the service's own {@code restTemplate} for outbound calls.
     */
    @Test
    void jsonConverters_areJackson2_inSpringMvcAndOnTheOutboundRestTemplate() {
        RequestMappingHandlerAdapter adapter = context.getBean(RequestMappingHandlerAdapter.class);
        HttpMessageConverter<?> mvc = firstJsonConverter(adapter.getMessageConverters());
        assertEquals("org.springframework.http.converter.json.MappingJackson2HttpMessageConverter",
                mvc.getClass().getName());
        assertSame(context.getBean(ObjectMapper.class),
                ((org.springframework.http.converter.json.AbstractJackson2HttpMessageConverter) mvc).getObjectMapper(),
                "MVC writes with the Boot-configured mapper");

        RestTemplate rest = context.getBean("restTemplate", RestTemplate.class);
        assertEquals("org.springframework.http.converter.json.MappingJackson2HttpMessageConverter",
                firstJsonConverter(rest.getMessageConverters()).getClass().getName());
    }

    private static HttpMessageConverter<?> firstJsonConverter(List<HttpMessageConverter<?>> converters) {
        for (HttpMessageConverter<?> c : converters) {
            if (c.canWrite(Map.class, MediaType.APPLICATION_JSON)) {
                return c;
            }
        }
        throw new AssertionError("no JSON converter among " + converters);
    }

    // ---------------------------------------------------------------- Kafka configuration

    @Test
    void consumerFactory_isConfiguredFromApplicationAndTracerProperties() {
        Map<String, Object> props = context.getBean(ConsumerFactory.class).getConfigurationProperties();
        assertEquals("[127.0.0.1:9]", listString(props.get("bootstrap.servers")));
        assertEquals("novu-bridge", props.get("group.id"));
        assertEquals("earliest", props.get("auto.offset.reset"));
        assertEquals("org.apache.kafka.common.serialization.StringDeserializer", className(props.get("key.deserializer")));
        assertEquals("org.egov.tracer.kafka.deserializer.HashMapDeserializer", className(props.get("value.deserializer")));
        assertEquals("false", String.valueOf(props.get("spring.json.use.type.headers")));
        assertEquals("[org.egov.tracer.kafka.KafkaTemplateLoggingInterceptors]", listString(props.get("interceptor.classes")));
    }

    @Test
    void producerFactory_isConfiguredFromApplicationAndTracerProperties() {
        Map<String, Object> props = context.getBean(ProducerFactory.class).getConfigurationProperties();
        assertEquals("[127.0.0.1:9]", listString(props.get("bootstrap.servers")));
        assertEquals("org.apache.kafka.common.serialization.StringSerializer", className(props.get("key.serializer")));
        assertEquals("org.springframework.kafka.support.serializer.JsonSerializer", className(props.get("value.serializer")));
        assertEquals("all", String.valueOf(props.get("acks")));
        // tracer.properties says spring.kafka.producer.linger.ms=100, which is not a Boot property:
        // nothing binds it, so the Kafka client's own default applies.
        assertNull(props.get("linger.ms"));
        assertEquals("[org.egov.tracer.kafka.KafkaTemplateLoggingInterceptors]", listString(props.get("interceptor.classes")));
    }

    @Test
    void listenerContainers_keepTopicsGroupAckModeAndTheCoreSmsOffsetOverride() {
        Map<String, MessageListenerContainer> byTopics = containersByTopics();
        assertEquals(new TreeMap<>(Map.of(
                        "complaints.domain.events,notifications.events", "domain",
                        "egov.core.notification.sms", "core-sms")).keySet(),
                new TreeMap<>(byTopics).keySet());

        MessageListenerContainer domain = byTopics.get("complaints.domain.events,notifications.events");
        MessageListenerContainer coreSms = byTopics.get("egov.core.notification.sms");
        for (MessageListenerContainer c : List.of(domain, coreSms)) {
            assertEquals("novu-bridge", c.getGroupId());
            assertEquals(ContainerProperties.AckMode.BATCH, c.getContainerProperties().getAckMode());
            assertFalse(c.getContainerProperties().isMissingTopicsFatal());
            assertFalse(c.isRunning(), "auto-startup is off in this test");
        }
        Properties domainOverrides = domain.getContainerProperties().getKafkaConsumerProperties();
        assertNull(domainOverrides.getProperty("auto.offset.reset"), "domain events use the factory's earliest");
        assertEquals("latest", coreSms.getContainerProperties().getKafkaConsumerProperties().getProperty("auto.offset.reset"),
                "replaying the core-SMS topic's retention would resend old OTPs");
    }

    /**
     * tracer's {@link KafkaConsumerErrorHandler} is the handler in force on both containers. With
     * {@code tracer.errorsPublish=false} it neither retries nor seeks: a record whose listener throws
     * is dropped. (A plain DefaultErrorHandler would instead retry it nine more times.)
     */
    @Test
    void listenerContainers_useTracersErrorHandler_whichDropsWithoutRetry() {
        KafkaConsumerErrorHandler tracerHandler = context.getBean(KafkaConsumerErrorHandler.class);
        for (MessageListenerContainer c : containersByTopics().values()) {
            assertSame(tracerHandler, ((AbstractMessageListenerContainer<?, ?>) c).getCommonErrorHandler());
        }
        assertTrue(tracerHandler.seeksAfterHandling());

        Consumer<?, ?> consumer = Mockito.mock(Consumer.class);
        MessageListenerContainer container = Mockito.mock(MessageListenerContainer.class);
        List<ConsumerRecord<?, ?>> remaining = List.of(
                new ConsumerRecord<>("complaints.domain.events", 0, 10L, "k1", Map.of("kind", "THIN")),
                new ConsumerRecord<>("complaints.domain.events", 0, 11L, "k2", Map.of("kind", "THIN")));
        tracerHandler.handleRemaining(new IllegalArgumentException("cannot bind"), remaining, consumer, container);
        Mockito.verifyNoInteractions(consumer);
    }

    private Map<String, MessageListenerContainer> containersByTopics() {
        Map<String, MessageListenerContainer> out = new HashMap<>();
        for (MessageListenerContainer c : context.getBean(KafkaListenerEndpointRegistry.class).getListenerContainers()) {
            String[] topics = c.getContainerProperties().getTopics();
            assertNotNull(topics);
            out.put(String.join(",", Arrays.stream(topics).sorted().toList()), c);
        }
        return out;
    }

    // ---------------------------------------------------------------- Kafka (de)serialisation

    @Test
    void valueDeserializer_asConfigured_readsAPgrEventIntoAHashMap_andIgnoresTypeHeaders() throws Exception {
        Deserializer<Object> deserializer = configuredDeserializer();
        RecordHeaders headers = new RecordHeaders();
        headers.add("__TypeId__", "com.example.DoesNotExist".getBytes(StandardCharsets.UTF_8));
        byte[] bytes = resource("/boot/envelope-with-unknown-fields.json").getBytes(StandardCharsets.UTF_8);

        Object value = deserializer.deserialize("complaints.domain.events", headers, bytes);
        assertInstanceOf(HashMap.class, value);
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) value;
        assertEquals("COMPLAINTS_WORKFLOW_TRANSITIONED", map.get("eventType"));
        assertEquals(Map.of("producerVersion", "9.9", "region", "east"), map.get("unknownTopLevel"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) map.get("data");
        assertEquals(3, data.get("attempt"));
        assertEquals(4_102_444_800_000L, data.get("dueAt"));
        assertEquals(2.5, data.get("weight"));
        assertEquals(Boolean.TRUE, data.get("escalated"));
        assertTrue(data.containsKey("closedAt") && data.get("closedAt") == null);
        assertEquals("2026-09-21T07:35:02.631Z", map.get("eventTime"), "a date stays the producer's string");
        assertEquals("Ñairobi – 東京", data.get("ward"));
        assertNull(deserializer.deserialize("complaints.domain.events", new RecordHeaders(), (byte[]) null), "a tombstone");
    }

    @Test
    void valueDeserializer_asConfigured_rejectsBytesThatAreNotJson() {
        Deserializer<Object> deserializer = configuredDeserializer();
        assertThrows(SerializationException.class, () -> deserializer.deserialize("complaints.domain.events",
                new RecordHeaders(), "not json at all".getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * The dead-letter record, built by the real consumer for an envelope the validator refuses, and
     * written by the configured value serializer: its JSON and its headers are what the DLQ holds.
     */
    @Test
    void valueSerializer_asConfigured_writesTheDeadLetterRecord() throws Exception {
        List<Object[]> pushed = new ArrayList<>();
        Producer capturing = new Producer() {
            @Override
            public void push(String tenantId, String topic, Object value) {
                pushed.add(new Object[] {tenantId, topic, value});
            }
        };
        DomainEventConsumer consumer = new DomainEventConsumer(context.getBean(ObjectMapper.class),
                context.getBean(DispatchPipelineService.class), context.getBean(ThinEventPipelineService.class),
                capturing, context.getBean(NovuBridgeConfiguration.class));
        NotificationEvent invalid = NotificationEvent.builder()
                .schemaVersion("1").eventId("evt-dlq-1").eventType("COMPLAINTS_WORKFLOW_TRANSITIONED")
                .module("Complaints").eventName("COMPLAINTS.WORKFLOW.ASSIGN").tenantId("ke.bomet")
                .channel("SMS").subscriberId("ke.bomet:u1")
                .data(new LinkedHashMap<>(Map.of("complaintNo", "PGR-1")))
                .build(); // no renderedBody
        consumer.handle(invalid, "complaints.domain.events");

        assertEquals(1, pushed.size());
        assertEquals("ke.bomet", pushed.get(0)[0]);
        assertEquals("novu-bridge.dlq", pushed.get(0)[1]);

        Serializer<Object> serializer = configuredSerializer();
        RecordHeaders headers = new RecordHeaders();
        byte[] bytes = serializer.serialize("novu-bridge.dlq", headers, pushed.get(0)[2]);
        JsonNode written = JSON.readTree(bytes);
        assertEquals(JSON.readTree(resource("/boot/dlq-record.json")), written, new String(bytes, StandardCharsets.UTF_8));
        assertEquals(List.of("schemaVersion", "eventId", "eventType", "eventTime", "producer", "module", "eventName",
                        "entityType", "entityId", "tenantId", "channel", "subscriberId", "contact", "renderedBody",
                        "subject", "transactionId", "templateKey", "templateId", "contentVariables", "data"),
                fieldOrder(written.get("event")), "the envelope is written in declaration order");

        Map<String, String> headerValues = new TreeMap<>();
        for (Header h : headers) {
            headerValues.put(h.key(), new String(h.value(), StandardCharsets.UTF_8));
        }
        assertEquals(Map.of("__TypeId__", "java.util.HashMap", "__KeyTypeId__", "java.lang.Object",
                "__ContentTypeId__", "java.lang.Object"), headerValues);
    }

    @SuppressWarnings("unchecked")
    private Deserializer<Object> configuredDeserializer() {
        Map<String, Object> props = context.getBean(ConsumerFactory.class).getConfigurationProperties();
        Deserializer<Object> d = (Deserializer<Object>) instantiate(className(props.get("value.deserializer")));
        d.configure(props, false);
        return d;
    }

    @SuppressWarnings("unchecked")
    private Serializer<Object> configuredSerializer() {
        Map<String, Object> props = context.getBean(ProducerFactory.class).getConfigurationProperties();
        Serializer<Object> s = (Serializer<Object>) instantiate(className(props.get("value.serializer")));
        s.configure(props, false);
        return s;
    }

    private static Object instantiate(String className) {
        try {
            return Class.forName(className).getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("cannot instantiate " + className, e);
        }
    }

    private static String className(Object configured) {
        return configured instanceof Class<?> c ? c.getName() : String.valueOf(configured);
    }

    private static String listString(Object configured) {
        if (configured instanceof List<?> list) {
            return list.stream().map(BootContextWiringTest::className).toList().toString();
        }
        if (configured instanceof Class<?> c) {
            return "[" + c.getName() + "]";
        }
        return Arrays.stream(String.valueOf(configured).split(",")).map(String::trim).toList().toString();
    }
}
