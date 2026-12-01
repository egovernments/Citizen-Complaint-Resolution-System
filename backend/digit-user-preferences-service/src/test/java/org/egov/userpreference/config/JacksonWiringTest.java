package org.egov.userpreference.config;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.egov.userpreference.web.model.PreferenceRequest;
import org.egov.userpreference.web.model.PreferenceResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The request and response bodies go through the Jackson 2
 * ({@code com.fasterxml.jackson}) mapper the application context builds from
 * {@code application.properties}.
 *
 * <p>The models depend on it: {@code Preference.payload} is a Jackson 2
 * {@code JsonNode}, {@code UserInfo.id} carries a Jackson 2
 * {@code @JsonDeserialize}, and the key-casing tolerance Go gave callers comes
 * from mapper features set in properties. A JSON converter backed by any other
 * mapper, or a properties prefix the auto-configuration no longer reads, would
 * leave the application booting while those quietly stop applying.
 */
@SpringBootTest
@ActiveProfiles("test")
class JacksonWiringTest {

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private RequestMappingHandlerAdapter handlerAdapter;

    @Test
    void theContextMapperCarriesTheConfiguredFeatures() {
        assertTrue(objectMapper.isEnabled(MapperFeature.ACCEPT_CASE_INSENSITIVE_PROPERTIES),
                "accept-case-insensitive-properties");
        assertFalse(objectMapper.isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES),
                "fail-on-unknown-properties");
        assertFalse(objectMapper.isEnabled(SerializationFeature.FAIL_ON_EMPTY_BEANS),
                "fail-on-empty-beans");
    }

    @Test
    void requestBodiesAreReadByTheContextMapper() {
        assertJsonConverterIsTheContextMapper(firstJsonConverter(true, PreferenceRequest.class));
    }

    @Test
    void responseBodiesAreWrittenByTheContextMapper() {
        assertJsonConverterIsTheContextMapper(firstJsonConverter(false, PreferenceResponse.class));
    }

    private void assertJsonConverterIsTheContextMapper(HttpMessageConverter<?> converter) {
        MappingJackson2HttpMessageConverter jackson2 =
                assertInstanceOf(MappingJackson2HttpMessageConverter.class, converter);
        assertSame(objectMapper, jackson2.getObjectMapper());
    }

    /** The converter Spring MVC would pick: the first one that handles the type as JSON. */
    private HttpMessageConverter<?> firstJsonConverter(boolean read, Class<?> type) {
        return handlerAdapter.getMessageConverters().stream()
                .filter(converter -> read
                        ? converter.canRead(type, MediaType.APPLICATION_JSON)
                        : converter.canWrite(type, MediaType.APPLICATION_JSON))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no converter handles " + type.getSimpleName() + " as JSON"));
    }
}
