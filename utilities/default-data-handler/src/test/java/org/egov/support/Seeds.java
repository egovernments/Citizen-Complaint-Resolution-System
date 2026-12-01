package org.egov.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Reads the seed files the service ships, with {@code {tenantid}} replaced, so tests derive their
 * expectations from the data rather than from hard-coded counts.
 */
public final class Seeds {

    private static final ObjectMapper JSON = new ObjectMapper();

    private Seeds() { }

    public static String read(Resource resource) {
        try (InputStream in = resource.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    public static Resource[] resources(String pattern) {
        try {
            return new PathMatchingResourcePatternResolver().getResources(pattern);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    public static JsonNode tree(String json) {
        try {
            return JSON.readTree(json);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /** Every SchemaDefinition in classpath:schema/*.json, keyed by code. */
    public static Map<String, JsonNode> schemaDefinitions(String tenantId) {
        Map<String, JsonNode> byCode = new TreeMap<>();
        for (Resource resource : resources("classpath:schema/*.json")) {
            for (JsonNode node : tree(read(resource).replace("{tenantid}", tenantId))) {
                byCode.put(node.get("code").asText(), node);
            }
        }
        return byCode;
    }

    /** schemaCode (file name) to its records, for an MDMS data glob such as classpath:mdmsData/**&#47;*.json. */
    public static Map<String, List<JsonNode>> mdmsRecords(String pattern, String tenantId) {
        Map<String, List<JsonNode>> bySchema = new TreeMap<>();
        for (Resource resource : resources(pattern)) {
            String name = resource.getFilename();
            if (name == null || !name.endsWith(".json")) continue;
            List<JsonNode> records = new ArrayList<>();
            for (JsonNode node : tree(read(resource))) {
                records.add(tree(node.toString().replace("{tenantid}", tenantId)));
            }
            bySchema.put(name.substring(0, name.length() - ".json".length()), records);
        }
        return bySchema;
    }

    public static List<JsonNode> array(String classpathLocation, String tenantId) {
        List<JsonNode> out = new ArrayList<>();
        for (Resource resource : resources(classpathLocation)) {
            tree(read(resource).replace("{tenantid}", tenantId)).forEach(out::add);
        }
        return out;
    }

    /** All localisation messages under classpath:localisations/*&#47;*.json, as the service would send them. */
    public static List<JsonNode> localisationMessages(String tenantId) {
        List<JsonNode> out = new ArrayList<>();
        for (Resource resource : resources("classpath:localisations/*/*.json")) {
            String content = read(resource);
            if ("dynamic-labels.json".equalsIgnoreCase(resource.getFilename())) {
                content = content.replace("{tenantid}", tenantId.toUpperCase());
            }
            tree(content).forEach(out::add);
        }
        return out;
    }
}
