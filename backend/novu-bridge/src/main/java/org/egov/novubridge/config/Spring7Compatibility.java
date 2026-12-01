package org.egov.novubridge.config;

import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.List;

/**
 * Spring Framework 7 adapter for the egov {@code tracer} library (2.9.0-SNAPSHOT, built for Spring 6)
 * and for this service's RestTemplate. Delete it once tracer ships a Spring 7 build and the DIGIT
 * contracts move to Jackson 3.
 *
 * <ol>
 * <li>tracer's {@code TracerConfiguration} defines a {@code logAwareRestTemplate} bean that cannot work
 * on Spring 7. Creating it calls {@code SimpleClientHttpRequestFactory#setOutputStreaming(boolean)},
 * and its {@code RestTemplateLoggingInterceptor} calls {@code HttpHeaders#get(Object)} on every request.
 * Spring 7 removed both, so the context would not start, and every call through that bean would throw
 * {@code NoSuchMethodError}. This service never uses that bean: every client takes the
 * {@code restTemplate} bean of {@link MainConfiguration}. So the post-processor below removes tracer's
 * bean definition. No tracer code is copied.</li>
 * <li>Spring 7's {@code RestTemplate} uses Jackson 3 for JSON whenever Jackson 3 is on the class
 * path, and Flyway 12 puts it there. The egov contracts ({@code RequestInfo} and the rest) are
 * Jackson 2 classes, so {@link #withJackson2Json} gives a RestTemplate back the Jackson 2 converter
 * that Spring 6 used.</li>
 * </ol>
 */
@Configuration(proxyBeanMethods = false)
public class Spring7Compatibility {

    static final String TRACER_REST_TEMPLATE = "logAwareRestTemplate";

    @Bean
    static BeanDefinitionRegistryPostProcessor removeTracersLogAwareRestTemplate() {
        return registry -> {
            if (registry.containsBeanDefinition(TRACER_REST_TEMPLATE)) {
                registry.removeBeanDefinition(TRACER_REST_TEMPLATE);
            }
        };
    }

    /** Replaces Spring 7's Jackson 3 JSON converter with the Jackson 2 one Spring 6 used by default. */
    @SuppressWarnings("removal")
    public static RestTemplate withJackson2Json(RestTemplate rest) {
        List<HttpMessageConverter<?>> converters = new ArrayList<>(rest.getMessageConverters());
        converters.replaceAll(c -> c instanceof JacksonJsonHttpMessageConverter ? new MappingJackson2HttpMessageConverter() : c);
        rest.setMessageConverters(converters);
        return rest;
    }
}
