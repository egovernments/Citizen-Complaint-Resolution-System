package org.egov.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * An in-process stand-in for every egov service the default-data-handler calls (mdms-v2,
 * localization, user, user-otp, hrms, workflow, tenant-management, config-service, boundary,
 * elasticsearch). It records every request it receives and answers with a fixed, minimal
 * success body per endpoint.
 *
 * <p>It is built on the JDK's own {@code com.sun.net.httpserver} on purpose: it depends on no
 * Spring, Jackson or WireMock version, so the same assertions run unchanged before and after a
 * framework upgrade.</p>
 */
public final class RecordingStubServer {

    /** One request as it arrived on the wire. Header names are lower-cased. */
    public record Recorded(String method, String path, String query, Map<String, List<String>> headers, String body) {
        public String header(String name) {
            List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
            return values == null || values.isEmpty() ? null : values.get(0);
        }
    }

    private record Override(Predicate<Recorded> when, int status, String body) { }

    private static final RecordingStubServer SHARED = new RecordingStubServer();

    private final HttpServer server;
    private final List<Recorded> recorded = new CopyOnWriteArrayList<>();
    private final List<Override> overrides = new CopyOnWriteArrayList<>();

    private RecordingStubServer() {
        // Without TCP_NODELAY every keep-alive request waits ~40 ms for a delayed ACK.
        System.setProperty("sun.net.httpserver.nodelay", "true");
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException("cannot start the stub server", e);
        }
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newFixedThreadPool(8, r -> {
            Thread t = new Thread(r, "egov-stub");
            t.setDaemon(true);
            return t;
        }));
        server.start();
    }

    public static RecordingStubServer shared() {
        return SHARED;
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public List<Recorded> requests() {
        return new ArrayList<>(recorded);
    }

    public List<Recorded> requests(Predicate<Recorded> filter) {
        return recorded.stream().filter(filter).collect(Collectors.toList());
    }

    /** Waits until at least {@code count} recorded requests match, then a further quiet period so no stragglers are missed. */
    public List<Recorded> await(Predicate<Recorded> filter, int count, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (requests(filter).size() < count && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        // Settle: keep waiting while the count is still moving, so an over-count shows up too.
        int last = -1;
        while (requests(filter).size() != last && System.nanoTime() < deadline) {
            last = requests(filter).size();
            Thread.sleep(500);
        }
        return requests(filter);
    }

    /** Answer matching requests with this status and body instead of the default. */
    public void override(Predicate<Recorded> when, int status, String body) {
        overrides.add(new Override(when, status, body));
    }

    public void clearOverrides() {
        overrides.clear();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String body;
        try (InputStream in = exchange.getRequestBody()) {
            body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Map<String, List<String>> headers = new TreeMap<>();
        exchange.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), List.copyOf(v)));
        Recorded request = new Recorded(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                exchange.getRequestURI().getRawQuery(), headers, body);
        recorded.add(request);

        int status = 200;
        String response = defaultResponse(request.path());
        for (Override o : overrides) {
            if (o.when().test(request)) {
                status = o.status();
                response = o.body();
                break;
            }
        }
        if (response == null) {
            status = 404;
            response = "{\"stub\":\"no route\"}";
        }
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String defaultResponse(String path) {
        if (path.endsWith("/mdms-v2/v2/_search")) return "{\"ResponseInfo\":null,\"mdms\":[]}";
        if (path.contains("/mdms-v2/v2/_create")) return "{\"ResponseInfo\":null,\"mdms\":[]}";
        if (path.endsWith("/mdms-v2/schema/v1/_create")) return "{\"ResponseInfo\":null,\"SchemaDefinitions\":[]}";
        if (path.endsWith("/mdms-v2/defaultdata/_create")) return "{}";
        if (path.endsWith("/user/users/_createnovalidate")) return "{\"responseInfo\":null,\"user\":[{\"id\":1,"
                + "\"uuid\":\"stub-user-uuid\",\"userName\":\"stub-user\",\"name\":\"Stub User\",\"type\":\"EMPLOYEE\","
                + "\"tenantId\":\"stub\",\"createdDate\":\"01-01-2024 10:00:00\","
                + "\"roles\":[{\"code\":\"SUPERUSER\",\"name\":\"Super User\",\"tenantId\":\"stub\"}]}]}";
        if (path.endsWith("/user/users/_updatenovalidate")) return "{\"responseInfo\":null,\"user\":[]}";
        if (path.endsWith("/egov-hrms/employees/_create")) return "{\"ResponseInfo\":null,\"Employees\":[{\"code\":\"EMP\","
                + "\"user\":{\"userName\":\"EMP-USER\",\"name\":\"Stub Employee\",\"tenantId\":\"stub\",\"roles\":[]}}]}";
        if (path.endsWith("/localization/messages/v1/_upsert")) return "{\"messages\":[]}";
        if (path.endsWith("/egov-workflow-v2/egov-wf/businessservice/_create")) return "{\"BusinessServices\":[]}";
        if (path.endsWith("/tenant-management/tenant/config/_search")) return "{\"tenantConfigs\":[]}";
        if (path.endsWith("/tenant-management/tenant/config/_create")) return "{\"tenantConfigs\":[]}";
        if (path.endsWith("/user-otp/v1/_send")) return "{\"isSuccessful\":true}";
        if (path.contains("/config-service/config/v1/_create/")) return "{}";
        if (path.contains("/boundary-service/")) return "{}";
        if (path.endsWith("/_bulk")) return "{\"errors\":false,\"items\":[]}";
        if (path.endsWith("/echo")) return "{\"ResponseInfo\":{\"status\":\"ok\"},\"unknownTopLevel\":1,"
                + "\"mdms\":[{\"id\":\"1\",\"tenantId\":\"t1\",\"schemaCode\":\"a.b\",\"uniqueIdentifier\":\"u\","
                + "\"data\":{\"code\":\"X\",\"nested\":{\"n\":[1,2,3]},\"nil\":null},\"isActive\":true,\"unknownInRow\":\"ignored\"}]}";
        return null;
    }
}
