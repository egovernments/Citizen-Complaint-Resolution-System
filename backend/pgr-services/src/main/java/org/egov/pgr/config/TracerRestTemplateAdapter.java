package org.egov.pgr.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.BufferingClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.client.RestTemplate;

import java.util.List;

/**
 * Spring Framework 7 adapter for {@code org.egov.services:tracer:2.9.0-SNAPSHOT} (egov's Nexus has
 * no tracer built for Spring 7; newest is 2.10.0-alpha-SNAPSHOT on Boot 3.5). Delete it once tracer is.
 *
 * <p>tracer's {@code logAwareRestTemplate} bean calls {@code SimpleClientHttpRequestFactory
 * .setOutputStreaming}, and its {@code RestTemplateLoggingInterceptor} calls
 * {@code HttpHeaders.get(Object)}; Spring 7 removed both (NoSuchMethodError at startup, then on
 * every outbound call). This replaces that one bean, same name, with the same RestTemplate: a
 * buffering factory (body sent with a Content-Length) and an interceptor doing what tracer's did
 * by default (x-correlation-id and tenantId headers from the MDC, one INFO line each way, same
 * logger name; tracer's opt-in body logging is not carried over). Its JSON converter is pinned
 * to Jackson 2, see {@link #jackson2}.
 */
@Configuration(proxyBeanMethods = false)
public class TracerRestTemplateAdapter {

    private static final Logger log = LoggerFactory.getLogger("org.egov.tracer.http.RestTemplateLoggingInterceptor");

    @Bean
    static BeanDefinitionRegistryPostProcessor tracerRestTemplateReplacement() {
        return registry -> {
            if (registry.containsBeanDefinition("logAwareRestTemplate")) {
                registry.removeBeanDefinition("logAwareRestTemplate");
                RootBeanDefinition replacement = new RootBeanDefinition(TracerRestTemplateAdapter.class);
                replacement.setFactoryMethodName("logAwareRestTemplate");
                registry.registerBeanDefinition("logAwareRestTemplate", replacement);
            }
        };
    }

    public static RestTemplate logAwareRestTemplate() {
        RestTemplate restTemplate = jackson2(new RestTemplate(
                new BufferingClientHttpRequestFactory(new SimpleClientHttpRequestFactory())));
        ClientHttpRequestInterceptor tracing = (request, body, execution) -> {
            request.getHeaders().add("x-correlation-id", MDC.get("CORRELATION_ID"));
            if (request.getHeaders().getOrEmpty("tenantId").isEmpty())
                request.getHeaders().add("tenantId", MDC.get("TENANTID"));
            log.info("Sending request to {} with verb {}", request.getURI(), request.getMethod().name());
            try {
                var response = execution.execute(request, body);
                log.info("Received response from {}", request.getURI());
                return response;
            } catch (Exception e) {
                log.warn(String.format("Received error response from %s", request.getURI()), e);
                throw e;
            }
        };
        restTemplate.setInterceptors(List.of(tracing));
        return restTemplate;
    }

    /**
     * Spring 7's default RestTemplate converters pick Jackson 3 whenever it is on the classpath
     * (Flyway 12 puts it there); egov payloads are read into Jackson 2 types (JsonNode, models),
     * so swap in the Jackson 2 converter RestTemplate used by default under Spring 6.
     */
    @SuppressWarnings("removal")
    public static RestTemplate jackson2(RestTemplate restTemplate) {
        restTemplate.getMessageConverters().replaceAll(converter -> converter instanceof JacksonJsonHttpMessageConverter
                ? new MappingJackson2HttpMessageConverter() : converter);
        return restTemplate;
    }
}
