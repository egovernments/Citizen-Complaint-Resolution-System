package org.egov.config.service.validator;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.egov.config.client.MdmsV2Client;
import org.egov.config.repository.ConfigDataRepository;
import org.egov.config.utils.CustomException;
import org.egov.config.web.model.ConfigData;
import org.egov.config.web.model.ConfigDataCriteria;
import org.egov.config.web.model.ConfigDataRequest;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Pattern;

@Component
@Slf4j
@RequiredArgsConstructor
public class ConfigDataValidator {

    private final MdmsV2Client mdmsV2Client;
    private final ConfigDataRepository repository;

    @Value("${mdms.v2.validation.enabled:true}")
    private boolean schemaValidationEnabled;

    /**
     * The only external IRIs a schema may load: the meta-schemas bundled in the validator jar.
     * The library maps {@code http(s)://json-schema.org/<path>} to {@code classpath:<path>} and
     * always consults the class path, even with remote fetching off, so a looser rule would let
     * an MDMS record read any resource in the service jar ({@code classpath:application.properties},
     * {@code https://json-schema.org/application.properties}).
     */
    private static final Pattern BUNDLED_META_SCHEMA = Pattern.compile(
            "https?://json-schema\\.org/(draft-0[4-7]/schema|draft/(2019-09|2020-12)/(schema|meta/[a-z-]+))#?");

    /**
     * The dialect comes from the schema's own {@code $schema}; draft-07 when it has none.
     * A {@code $ref} or {@code $schema} may only resolve to a bundled meta-schema or to the
     * document itself: never to a URL, a file or a class path resource named in an MDMS record.
     */
    private static final SchemaRegistry SCHEMA_REGISTRY = SchemaRegistry.withDefaultDialect(
            SpecificationVersion.DRAFT_7,
            builder -> builder.schemaLoader(loader -> loader
                    .fetchRemoteResources(false)
                    .allow(iri -> iri != null && BUNDLED_META_SCHEMA.matcher(iri.toString()).matches())));

    public JSONObject validateCreate(ConfigDataRequest request) {
        ConfigData entry = request.getConfigData();

        if (entry.getTenantId() == null || entry.getTenantId().isBlank()) {
            throw new CustomException("INVALID_TENANT_ID", "tenantId is required");
        }
        if (entry.getData() == null) {
            throw new CustomException("INVALID_DATA", "data is required");
        }

        JSONObject schema = null;
        if (schemaValidationEnabled) {
            schema = mdmsV2Client.fetchSchemaDefinition(entry.getTenantId(), entry.getSchemaCode());
            if (schema != null) {
                validateDataAgainstSchema(entry.getData(), schema, entry.getSchemaCode());
            }
        }

        return schema;
    }

    public JSONObject validateUpdate(ConfigDataRequest request) {
        ConfigData entry = request.getConfigData();

        if (entry.getId() == null || entry.getId().isBlank()) {
            throw new CustomException("INVALID_ID", "id is required for update");
        }

        List<ConfigData> existing = repository.search(ConfigDataCriteria.builder()
                .ids(Set.of(entry.getId()))
                .limit(1)
                .offset(0)
                .build());
        if (existing.isEmpty()) {
            throw new CustomException("CONFIG_NOT_FOUND", "No config entry found with id=" + entry.getId());
        }

        ConfigData current = existing.get(0);
        entry.setSchemaCode(current.getSchemaCode());
        entry.setTenantId(current.getTenantId());
        entry.setUniqueIdentifier(current.getUniqueIdentifier());

        if (entry.getIsActive() == null) {
            entry.setIsActive(current.getIsActive());
        }
        if (entry.getAuditDetails() == null && current.getAuditDetails() != null) {
            entry.setAuditDetails(current.getAuditDetails());
        }

        JSONObject schema = null;
        if (schemaValidationEnabled && entry.getData() != null) {
            schema = mdmsV2Client.fetchSchemaDefinition(entry.getTenantId(), entry.getSchemaCode());
            if (schema != null) {
                validateDataAgainstSchema(entry.getData(), schema, entry.getSchemaCode());
            }
        }
        
        return schema;
    }

    public void checkDuplicate(ConfigData entry) {
        List<ConfigData> existing = repository.search(ConfigDataCriteria.builder()
                .tenantId(entry.getTenantId())
                .schemaCode(entry.getSchemaCode())
                .uniqueIdentifiers(Set.of(entry.getUniqueIdentifier()))
                .isActive(true)
                .limit(1)
                .offset(0)
                .build());
        if (!existing.isEmpty()) {
            throw new CustomException("DUPLICATE_RECORD",
                    "Record already exists for schemaCode=" + entry.getSchemaCode()
                            + " uniqueIdentifier=" + entry.getUniqueIdentifier()
                            + " tenantId=" + entry.getTenantId());
        }
    }

    /**
     * Error codes keep the shape clients already get: a single violation is reported as
     * {@code INVALID_DATA}, several as one {@code INVALID_DATA_<KEYWORD>} each (a repeated
     * keyword keeps its last message).
     *
     * <p>A schema the validator cannot use (unknown {@code $schema}, invalid keyword syntax, a
     * {@code $ref} it may not load) is the schema author's problem, not a server fault: it is
     * reported as a 400 {@code INVALID_SCHEMA} naming the schemaCode, and the library's message,
     * which can quote the schema or a resource it tried to read, stays in the server log.
     */
    void validateDataAgainstSchema(JsonNode data, JSONObject schemaObject, String schemaCode) {
        List<Error> violations;
        try {
            Schema schema = SCHEMA_REGISTRY.getSchema(schemaObject.toString());
            violations = schema.validate(data);
        } catch (RuntimeException e) {
            log.error("Schema for schemaCode={} cannot be used for validation", schemaCode, e);
            throw new CustomException("INVALID_SCHEMA", "The schema for schemaCode=" + schemaCode
                    + " cannot be used for validation: check its $schema, $ref and keyword syntax");
        }
        if (violations.isEmpty()) {
            return;
        }
        Map<String, String> errors = new LinkedHashMap<>();
        if (violations.size() == 1) {
            errors.put("INVALID_DATA", violations.get(0).getMessage());
        } else {
            for (Error violation : violations) {
                String keyword = violation.getKeyword();
                String code = keyword == null || keyword.isBlank()
                        ? "INVALID_DATA" : "INVALID_DATA_" + keyword.toUpperCase(Locale.ROOT);
                errors.put(code, violation.getMessage());
            }
        }
        throw new CustomException(errors);
    }
}
