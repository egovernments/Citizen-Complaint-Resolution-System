package org.egov.config.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.List;

/**
 * HTTP Client Configuration for RestTemplate with proper timeout settings.
 * This ensures that the enc-client library uses a properly configured HTTP client.
 */
@Configuration
@Slf4j
public class HttpClientConfig {

    @Value("${http.client.connection.timeout:30000}")
    private int connectionTimeout;

    @Value("${http.client.read.timeout:60000}")
    private int readTimeout;

    /**
     * Configure RestTemplate with proper timeout settings.
     * This bean will be used by enc-client library internally.
     */
    @Bean
    @Primary
    public RestTemplate restTemplate() {
        RestTemplate restTemplate = useJackson2Json(new RestTemplate(clientHttpRequestFactory()));
        
        log.info("RestTemplate configured with connectionTimeout={} ms, readTimeout={} ms", 
                connectionTimeout, readTimeout);
        
        return restTemplate;
    }

    /**
     * Spring Framework 7 gives a new RestTemplate a Jackson 3 JSON converter whenever Jackson 3
     * is on the class path, and Flyway 12 puts it there. The MDMS v2 and egov-enc-service
     * replies are read into Jackson 2 {@code JsonNode}, which Jackson 3 cannot build
     * ("Type definition error"), so the Jackson 3 JSON converter is replaced, in place, by
     * Spring's Jackson 2 converter: the one RestTemplate used by default under Spring 6.
     * Drop this when the service moves to Jackson 3.
     */
    @SuppressWarnings("removal")
    static RestTemplate useJackson2Json(RestTemplate restTemplate) {
        List<HttpMessageConverter<?>> converters = new ArrayList<>(restTemplate.getMessageConverters());
        converters.replaceAll(c -> c instanceof JacksonJsonHttpMessageConverter
                ? new MappingJackson2HttpMessageConverter() : c);
        if (converters.stream().noneMatch(MappingJackson2HttpMessageConverter.class::isInstance)) {
            converters.add(new MappingJackson2HttpMessageConverter());
        }
        restTemplate.setMessageConverters(converters);
        return restTemplate;
    }

    /**
     * Configure HTTP request factory with timeout settings.
     */
    @Bean
    public ClientHttpRequestFactory clientHttpRequestFactory() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        
        // Connection timeout: Time to establish connection
        factory.setConnectTimeout(connectionTimeout);
        
        // Read timeout: Time to wait for response after connection is established
        factory.setReadTimeout(readTimeout);
        
        return factory;
    }
}