package org.egov.config;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.egov.handler.config.ServiceConfiguration;
import org.egov.handler.web.models.Role;
import org.egov.handler.web.models.Tenant;
import org.egov.support.StubbedContextTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Property binding into {@link ServiceConfiguration} (plain, composed and SpEL-split values), the
 * Jackson 2 ObjectMapper bean the service injects everywhere, and the two scheduled jobs.
 */
class ApplicationConfigurationTest extends StubbedContextTestBase {

    @Autowired
    private ServiceConfiguration config;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ApplicationContext context;

    @Test
    void composedUrisJoinHostAndPath() {
        String base = STUB.baseUrl();
        assertEquals(base + "/mdms-v2/defaultdata/_create", config.getMdmsDefaultDataCreateURI());
        assertEquals(base + "/mdms-v2/schema/v1/_create", config.getMdmsSchemaCreateURI());
        assertEquals(base + "/mdms-v2/schema/v1/_search", config.getMdmsSchemaSearchURI());
        assertEquals(base + "/mdms-v2/v2/_create/{schemaCode}", config.getMdmsDataCreateURI());
        assertEquals(base + "/mdms-v2/v2/_search", config.getMdmsDataSearchURI());
        assertEquals(base + "/localization/defaultdata/_create", config.getLocalizationDefaultDataCreateURI());
        assertEquals(base + "/localization/messages/v1/_upsert", config.getUpsertLocalizationURI());
        assertEquals(base + "/tenant-management/tenant/config/_create", config.getTenantConfigCreateURI());
        assertEquals(base + "/tenant-management/tenant/config/_search", config.getTenantConfigSearchURI());
        assertEquals(base + "/egov-workflow-v2/egov-wf/businessservice/_create", config.getWfBusinessServiceCreateURI());
        assertEquals(base + "/boundary-service/boundary-hierarchy-definition/_create", config.getHierarchyDefinitionCreateUri());
        assertEquals(base + "/boundary-service/boundary/_create", config.getBoundaryEntityCreateUri());
        assertEquals(base + "/boundary-service/boundary-relationships/_create", config.getBoundaryRelationshipCreateUri());
        // Host ends in '/', endpoint starts with '/': the double slash is in the configured string.
        assertEquals(base + "//config-service/config/v1/_create/{configCode}", config.getConfigDataCreateURI());
    }

    @Test
    void plainValuesBind() {
        assertEquals("create-tenant", config.getCreateTopic());
        assertEquals(SCHED_TENANT, config.getDefaultTenantId());
        assertEquals("/user/users", config.getUserContextPath());
        assertEquals("/_createnovalidate", config.getUserCreateEndpoint());
        assertEquals("/user/_search", config.getUserSearchEndpoint());
        assertEquals("/_updatenovalidate", config.getUserUpdateEndpoint());
        assertEquals("/user-otp/v1/_send", config.getUserOtpSendEndpoint());
        assertEquals("/egov-hrms/employees/_create", config.getHrmsCreatePath());
        assertEquals("digit-tenants", config.getTenantLocalizationModule());
        assertEquals("egov.core.notification.email", config.getEmailTopic());
        assertEquals("elastic", config.getEsUsername());
        assertEquals("", config.getEsPassword());
        assertEquals(9200, config.getElasticsearchPort());
        assertEquals("_bulk", config.getBulkIndexPath());
        assertEquals("4", config.getMaxExecution());
        assertTrue(config.isDevEnabled());
        assertEquals("classpath:mdmsData/**/*.json", config.getDefaultMdmsDataPath());
        assertEquals("classpath:mdmsData-dev/**/*.json", config.getDevMdmsDataPath());
        assertEquals("classpath:User.json", config.getDefaultUserDataFile());
        assertEquals("classpath:User-dev.json", config.getDevUserDataFile());
        assertEquals("classpath:HRMS.json", config.getDefaultEmployeeDataFile());
        assertEquals("classpath:HRMS-dev.json", config.getDevEmployeeDataFile());
        assertEquals("classpath:localisations/*/*.json", config.getDefaultLocalizationDataPath());
        assertEquals("classpath:localisations/*/*.json", config.getDevLocalizationDataPath());
        assertEquals("classpath:configData/**/*.json", config.getDefaultConfigDataPath());
    }

    @Test
    void spelSplitListsAndMapBind() {
        assertEquals(List.of("en_IN", "hi_IN"), config.getDefaultLocalizationLocaleList());
        assertEquals(List.of("digit-ui", "digit-sandbox", "rainmaker-common", "digit-privacy-policy", "rainmaker-pgr", "rainmaker-hr",
                "rainmaker-workbench", "rainmaker-mdms", "rainmaker-schema"), config.getDefaultLocalizationModuleList());
        List<String> schemas = config.getDefaultMdmsSchemaList();
        assertEquals(32, schemas.size());
        assertEquals("RAINMAKER-PGR.ComplaintHierarchyDefinition", schemas.get(0));
        assertEquals("common-masters.AnalyticsProvider", schemas.get(31));
        assertTrue(schemas.contains("egov-location.TenantBoundary"));

        Map<String, List<String>> map = new TreeMap<>(config.getMdmsSchemacodeMap());
        assertEquals(List.of("HRMS", "PGR"), List.copyOf(map.keySet()));
        assertEquals(List.of("RAINMAKER-PGR.ComplaintHierarchyDefinition", "RAINMAKER-PGR.ComplaintHierarchy", "RAINMAKER-PGR.EscalationConfig",
                "common-masters.Department", "common-masters.IdFormat"), List.copyOf(map.get("PGR")));
        assertEquals(11, map.get("HRMS").size());
        assertEquals("egov-hrms.CampaignAssignmentFieldsConfig", map.get("HRMS").get(10));

        // excluded.mdms.schema.codes is unset: "".split(",") binds as one empty string.
        assertEquals(List.of(""), config.getExcludedMdmsSchemaCodes());
    }

    @Test
    void theInjectedObjectMapperIsJackson2_withBootsDefaults() throws Exception {
        assertFalse(objectMapper.isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES));
        assertFalse(objectMapper.isEnabled(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS));
        assertEquals(tree("{\"id\":null,\"name\":null,\"code\":\"C\",\"description\":null,\"createdBy\":null,\"createdDate\":\"2024-01-31\","
                        + "\"lastModifiedBy\":null,\"lastModifiedDate\":null,\"tenantId\":null}"),
                tree(objectMapper.writeValueAsString(Role.builder().code("C").createdDate(LocalDate.of(2024, 1, 31)).build())));
        Role role = objectMapper.readValue("{\"code\":\"C\",\"createdDate\":\"2024-02-29\",\"notAField\":1}", Role.class);
        assertEquals(LocalDate.of(2024, 2, 29), role.getCreatedDate());

        // Tenant.parentId is @JsonIgnore: never read, never written. This is what makes every
        // create-tenant event look like a root tenant to the consumer.
        Tenant tenant = objectMapper.readValue("{\"code\":\"x\",\"name\":\"X\",\"parentId\":\"pb\"}", Tenant.class);
        assertEquals(null, tenant.getParentId());
        assertFalse(objectMapper.writeValueAsString(tenant).contains("parentId"));
    }

    @Test
    void twoFixedDelayJobsAreScheduled_withTheirStartupDelays() {
        Map<String, FixedDelayTask> tasks = new TreeMap<>();
        for (ScheduledTaskHolder holder : context.getBeansOfType(ScheduledTaskHolder.class).values()) {
            for (ScheduledTask task : holder.getScheduledTasks()) {
                assertInstanceOf(FixedDelayTask.class, task.getTask());
                tasks.put(task.getTask().getRunnable().toString(), (FixedDelayTask) task.getTask());
            }
        }
        assertEquals(List.of("org.egov.StartupSchemaAndMasterDataInitializer.runOnceAfterStartup",
                "org.egov.StartupUserAndEmployeeInitializer.runPeriodically"), List.copyOf(tasks.keySet()));

        FixedDelayTask masterData = tasks.get("org.egov.StartupSchemaAndMasterDataInitializer.runOnceAfterStartup");
        assertEquals(Duration.ofSeconds(10), masterData.getInitialDelayDuration());
        assertEquals(Duration.ofMillis(Long.MAX_VALUE), masterData.getIntervalDuration());

        FixedDelayTask usersAndEmployees = tasks.get("org.egov.StartupUserAndEmployeeInitializer.runPeriodically");
        assertEquals(Duration.ofMinutes(4), usersAndEmployees.getInitialDelayDuration());
        assertEquals(Duration.ofMinutes(4), usersAndEmployees.getIntervalDuration());
    }
}
