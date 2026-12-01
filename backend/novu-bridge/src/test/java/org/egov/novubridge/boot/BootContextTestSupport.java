package org.egov.novubridge.boot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.egov.novubridge.NovuBridgeApp;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * The whole application, booted with Spring Boot's real auto-configuration and the egov
 * {@code tracer} library, on a random port, with no infrastructure: listener containers do not
 * start, Flyway does not run, nothing touches the database (the ledger is off) and the external
 * gates are off. Every test that extends this shares ONE context (identical configuration).
 *
 * <p>Deliberately written against APIs that exist unchanged in Spring Boot 3 and 4 (no
 * {@code @MockBean}, no {@code TestRestTemplate}, no {@code @LocalServerPort}, no auto-configuration
 * class names), so the same source runs before and after a framework upgrade and the results can be
 * compared test by test. HTTP goes through {@link HttpClient}, JSON is read with Jackson 2.
 */
@SpringBootTest(classes = NovuBridgeApp.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.kafka.bootstrap-servers=127.0.0.1:9",
                "spring.kafka.listener.auto-startup=false",
                "spring.flyway.enabled=false",
                "spring.datasource.url=jdbc:postgresql://127.0.0.1:9/none",
                "management.health.db.enabled=false",
                "novu.bridge.dispatch.log.enabled=false",
                "novu.bridge.preference.enabled=false",
                "novu.bridge.channel.policy.enabled=false",
                "novu.bridge.proxy.auth.enabled=false",
                // Environment-variable spellings, resolved through the ${ENV:default} placeholders
                // of application.properties, exactly as a deployment sets them.
                "NOVU_BRIDGE_CHANNELS_ENABLED=SMS, EMAIL",
                "NOVU_BRIDGE_CORE_SMS_DEFAULT_TENANT=ke",
                "NOVU_BRIDGE_PROVIDER_ADMIN_TENANTS=pg,mz",
                "NOVU_BRIDGE_NOTIFICATIONS_RECIPIENT_CAP=250",
                "NOVU_BRIDGE_CHANNEL_POLICY_CACHE_TTL_MS=1234",
                "NOVU_BRIDGE_KAFKA_INPUT_TOPICS=complaints.domain.events,notifications.events"
        })
abstract class BootContextTestSupport {

    static final ObjectMapper JSON = new ObjectMapper();
    static final String BASE = "/novu-bridge/novu-adapter/v1";

    @Autowired
    ApplicationContext context;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    int port() {
        Integer port = context.getEnvironment().getProperty("local.server.port", Integer.class);
        if (port == null) {
            throw new IllegalStateException("local.server.port is not set");
        }
        return port;
    }

    Reply get(String path) throws IOException, InterruptedException {
        return send(HttpRequest.newBuilder(uri(path)).GET());
    }

    Reply post(String path, String contentType, String body) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path))
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (contentType != null) {
            b.header("Content-Type", contentType);
        }
        return send(b);
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port() + path);
    }

    private Reply send(HttpRequest.Builder b) throws IOException, InterruptedException {
        HttpResponse<String> r = http.send(b.timeout(Duration.ofSeconds(20)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Reply(r.statusCode(), r.headers().firstValue("Content-Type").orElse(null), r.body());
    }

    record Reply(int status, String contentType, String body) {
        JsonNode json() throws IOException {
            return JSON.readTree(body);
        }

        @Override
        public String toString() {
            return status + " " + contentType + " " + body;
        }
    }

    /** The field names of an object node, in the order they were written. */
    static List<String> fieldOrder(JsonNode node) {
        List<String> names = new ArrayList<>();
        for (Iterator<String> it = node.fieldNames(); it.hasNext(); ) {
            names.add(it.next());
        }
        return names;
    }

    static String resource(String path) throws IOException {
        try (var in = BootContextTestSupport.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IOException("missing resource " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
