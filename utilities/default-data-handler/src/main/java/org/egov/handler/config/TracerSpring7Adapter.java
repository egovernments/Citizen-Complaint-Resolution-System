package org.egov.handler.config;

import lombok.extern.slf4j.Slf4j;
import org.egov.tracer.constants.TracerConstants;
import org.slf4j.MDC;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.BufferingClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Spring Framework 7 adapter for {@code org.egov.services:tracer:2.9.0-SNAPSHOT}, which is compiled
 * against Spring 6. Remove it once tracer publishes a Spring 7 build.
 *
 * <p>Tracer's {@code logAwareRestTemplate} bean calls {@code SimpleClientHttpRequestFactory.setOutputStreaming},
 * and its {@code RestTemplateLoggingInterceptor} calls {@code HttpHeaders.get(Object)}. spring-web 7 removed both,
 * so the bean, or else every outbound call, fails with {@code NoSuchMethodError}. Spring 7's RestTemplate also
 * prefers a Jackson 3 converter when Jackson 3 is on the classpath, while every payload here is Jackson 2.</p>
 *
 * <p>This replaces the {@code logAwareRestTemplate} bean definition with the same client: a buffered
 * {@link SimpleClientHttpRequestFactory}, Spring 6's JSON converters (Jackson 2, no YAML), and an interceptor that adds the same
 * {@code x-correlation-id} and {@code tenantId} headers from tracer's MDC keys and logs the same two lines.</p>
 */
@Slf4j
@Component
public class TracerSpring7Adapter implements BeanDefinitionRegistryPostProcessor {

    static final String REST_TEMPLATE_BEAN = "logAwareRestTemplate";
    private static final String JACKSON3_JSON_CONVERTER = "org.springframework.http.converter.json.JacksonJsonHttpMessageConverter";

    @Override
    public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) {
        if (registry.containsBeanDefinition(REST_TEMPLATE_BEAN)) {
            registry.removeBeanDefinition(REST_TEMPLATE_BEAN);
        }
        RootBeanDefinition definition = new RootBeanDefinition(TracerSpring7Adapter.class);
        definition.setFactoryMethodName("logAwareRestTemplate");
        registry.registerBeanDefinition(REST_TEMPLATE_BEAN, definition);
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
    }

    @SuppressWarnings("removal")
    static RestTemplate logAwareRestTemplate() {
        RestTemplate restTemplate = new RestTemplate(new BufferingClientHttpRequestFactory(new SimpleClientHttpRequestFactory()));
        List<HttpMessageConverter<?>> converters = new ArrayList<>(restTemplate.getMessageConverters());
        converters.replaceAll(c -> JACKSON3_JSON_CONVERTER.equals(c.getClass().getName()) ? new MappingJackson2HttpMessageConverter() : c);
        // Spring 7 also registers a YAML converter (jackson-dataformat-yaml comes in with swagger-core),
        // which adds application/yaml to every Accept header. Spring 6's RestTemplate had none.
        converters.removeIf(c -> c.getClass().getSimpleName().contains("Yaml"));
        restTemplate.setMessageConverters(converters);
        restTemplate.setInterceptors(List.of(TracerSpring7Adapter::propagateTracerHeaders));
        return restTemplate;
    }

    /** Tracer's RestTemplateLoggingInterceptor with detailed logging off (the default). */
    private static ClientHttpResponse propagateTracerHeaders(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        HttpHeaders headers = request.getHeaders();
        headers.add(TracerConstants.CORRELATION_ID_HEADER, MDC.get(TracerConstants.CORRELATION_ID_MDC));
        if (CollectionUtils.isEmpty(headers.get(TracerConstants.TENANT_ID_HEADER))) {
            headers.add(TracerConstants.TENANT_ID_HEADER, MDC.get(TracerConstants.TENANTID_MDC));
        }
        log.info("Sending request to {} with verb {}", request.getURI(), request.getMethod().name());
        ClientHttpResponse response = execution.execute(request, body);
        log.info("Received response from {}", request.getURI());
        return response;
    }
}
