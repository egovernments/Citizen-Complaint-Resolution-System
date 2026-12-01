package org.egov.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Boots the real application on a random port with every downstream egov host pointed at the
 * shared {@link RecordingStubServer}. All subclasses share one Spring context (same
 * configuration), so each test uses its own tenant id and filters the recorded requests by it.
 *
 * <p>Only version-neutral APIs are used here (no TestRestTemplate, no @LocalServerPort, no
 * @MockBean), so the tests compile and run unchanged on Spring Boot 3 and 4.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class StubbedContextTestBase {

    /** default.tenant.id for the test context: the startup scheduler seeds this tenant. */
    protected static final String SCHED_TENANT = "ddhsched";

    protected static final RecordingStubServer STUB = RecordingStubServer.shared();

    /** A plain Jackson 2 mapper for reading recorded bodies; independent of the app's beans. */
    protected static final ObjectMapper JSON = new ObjectMapper();

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Autowired
    protected Environment environment;

    @DynamicPropertySource
    static void pointEgovHostsAtTheStub(DynamicPropertyRegistry registry) {
        String base = STUB.baseUrl();
        registry.add("egov.mdms.host", () -> base);
        registry.add("egov.localization.host", () -> base);
        registry.add("egov.user.host", () -> base);
        registry.add("egov.user.otp.host", () -> base);
        registry.add("egov.tenant.management.host", () -> base);
        // The shipped value ends in '/', and the endpoint starts with one: keep that shape.
        registry.add("egov.config.host", () -> base + "/");
        registry.add("egov.workflow.host", () -> base);
        registry.add("egov.hrms.host", () -> base);
        registry.add("egov.boundary.host", () -> base);
        registry.add("egov.infra.indexer.host", () -> base + "/");
        registry.add("default.tenant.id", () -> SCHED_TENANT);
        // No broker in the build container; the listener is exercised by calling it directly
        // here and end to end by the black-box suite.
        registry.add("spring.kafka.listener.auto-startup", () -> "false");
    }

    protected String appUrl(String path) {
        return "http://127.0.0.1:" + environment.getProperty("local.server.port") + "/default-data-handler" + path;
    }

    protected HttpResponse<String> post(String path, String contentType, String body, String... headers) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(appUrl(path)))
                .timeout(Duration.ofSeconds(60))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        for (int i = 0; i + 1 < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    protected HttpResponse<String> get(String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(appUrl(path))).timeout(Duration.ofSeconds(30)).GET().build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    protected static JsonNode tree(String json) {
        try {
            return JSON.readTree(json);
        } catch (IOException e) {
            throw new AssertionError("not JSON: " + json, e);
        }
    }

    protected static JsonNode tree(RecordingStubServer.Recorded request) {
        return tree(request.body());
    }
}
