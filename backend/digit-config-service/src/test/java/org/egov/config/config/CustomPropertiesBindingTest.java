package org.egov.config.config;

import org.egov.config.support.HttpApi;
import org.egov.config.support.HttpApi.Resp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.util.Map;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Non-default values for the service's own properties must reach the beans that use them:
 * paging defaults, the JVM time zone and the RestTemplate read timeout.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.timezone=Africa/Maputo",
        "config.default.limit=7",
        "config.default.offset=2",
        "http.client.connection.timeout=1000",
        "http.client.read.timeout=400"
})
class CustomPropertiesBindingTest {

    private static final TimeZone ORIGINAL = TimeZone.getDefault();

    @AfterAll
    static void restoreTimeZone() {
        TimeZone.setDefault(ORIGINAL);
    }

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private ApplicationConfig applicationConfig;

    @Autowired
    private RestTemplate restTemplate;

    @Test
    void applicationConfigBindsAndSetsTheJvmTimeZone() {
        assertThat(applicationConfig.getDefaultLimit()).isEqualTo(7);
        assertThat(applicationConfig.getDefaultOffset()).isEqualTo(2);
        assertThat(applicationConfig.getTimeZone()).isEqualTo("Africa/Maputo");
        assertThat(TimeZone.getDefault().getID()).isEqualTo("Africa/Maputo");
    }

    @Test
    void searchUsesTheConfiguredPagingDefaults() {
        Resp r = new HttpApi("http://127.0.0.1:" + port + "/config-service")
                .post("/config/v1/_search", "{\"RequestInfo\":{},\"criteria\":{\"tenantId\":\"nobody.here\"}}");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json().get("pagination").get("limit").asInt()).isEqualTo(7);
        assertThat(r.json().get("pagination").get("offSet").asInt()).isEqualTo(2);
    }

    @Test
    void restTemplateAppliesTheConfiguredReadTimeout() throws Exception {
        // A listening socket that never answers: the TCP connect succeeds, the read hangs.
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            long start = System.nanoTime();
            Throwable t = catchThrowable(() -> restTemplate.postForObject(
                    "http://127.0.0.1:" + silent.getLocalPort() + "/x", Map.of("a", 1), String.class));
            long ms = (System.nanoTime() - start) / 1_000_000;

            assertThat(t).isInstanceOf(ResourceAccessException.class);
            assertThat(t).hasRootCauseInstanceOf(SocketTimeoutException.class);
            assertThat(ms).as("read timeout of 400 ms, not the 60 s default").isBetween(300L, 5_000L);
        }
    }
}
