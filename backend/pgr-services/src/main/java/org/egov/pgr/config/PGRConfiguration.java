package org.egov.pgr.config;


import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.egov.tracer.config.TracerConfiguration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.TimeZone;

@Component
@Data
@Import({TracerConfiguration.class})
@NoArgsConstructor
@AllArgsConstructor
public class PGRConfiguration {




    @Value("${app.timezone}")
    private String timeZone;

    @PostConstruct
    public void initialize() {
        TimeZone.setDefault(TimeZone.getTimeZone(timeZone));
    }

    @Bean
    @Autowired
    public MappingJackson2HttpMessageConverter jacksonConverter(ObjectMapper objectMapper) {
        MappingJackson2HttpMessageConverter converter = new MappingJackson2HttpMessageConverter();
        converter.setObjectMapper(objectMapper);
        return converter;
    }

    // User Config
    @Value("${egov.user.host}")
    private String userHost;

    @Value("${egov.user.context.path}")
    private String userContextPath;

    @Value("${egov.user.create.path}")
    private String userCreateEndpoint;

    @Value("${egov.user.search.path}")
    private String userSearchEndpoint;

    @Value("${egov.user.update.path}")
    private String userUpdateEndpoint;

    @Value("${egov.internal.microservice.user.uuid}")
    private String egovInternalMicroserviceUserUuid;

    //Idgen Config
    @Value("${egov.idgen.host}")
    private String idGenHost;

    @Value("${egov.idgen.path}")
    private String idGenPath;

    @Value("${egov.idgen.pgr.serviceRequestId.name}")
    private String serviceRequestIdGenName;

    @Value("${egov.idgen.pgr.serviceRequestId.format}")
    private String serviceRequestIdGenFormat;

    //Workflow Config
    @Value("${pgr.business.codes}")
    private List<String> businessServiceList;

    @Value("${egov.workflow.host}")
    private String wfHost;

    @Value("${egov.workflow.transition.path}")
    private String wfTransitionPath;

    @Value("${egov.workflow.businessservice.search.path}")
    private String wfBusinessServiceSearchPath;

    @Value("${egov.workflow.processinstance.search.path}")
    private String wfProcessInstanceSearchPath;

    @Value("${is.workflow.enabled}")
    private Boolean isWorkflowEnabled;


    // PGR Variables

    @Value("${pgr.complain.idle.time}")
    private Long complainMaxIdleTime;

    @Value("${pgr.kafka.create.topic}")
    private String createTopic;

    @Value("${pgr.kafka.migration.persister.topic}")
    private String batchCreateTopic;

    @Value("${pgr.kafka.update.topic}")
    private String updateTopic;

    @Value("${pgr.default.offset}")
    private Integer defaultOffset;

    @Value("${pgr.default.limit}")
    private Integer defaultLimit;

    @Value("${pgr.search.max.limit}")
    private Integer maxLimit;


    //MDMS
    @Value("${egov.mdms.host}")
    private String mdmsHost;

    @Value("${egov.mdms.search.endpoint}")
    private String mdmsEndPoint;

    //Accesscontrol — Tier-2 PDP condition lookup, see org.egov.pgr.policy
    @Value("${egov.accesscontrol.host}")
    private String accessControlHost;

    @Value("${egov.accesscontrol.actions.mdms.get.path}")
    private String accessControlActionsMdmsGetPath;

    // Explicit rollout gate for org.egov.pgr.policy.AccessPolicyRegistry#getCondition: false (the
    // default) preserves today's backward-compatible behavior — a missing/invisible
    // ACCESSCONTROL-ACTIONS-TEST entry for an action allows, same as before ABAC existed. A tenant
    // only gets the ABAC-strict "missing action fails closed" behavior once it explicitly opts in
    // here, after its policies are fully authored — never as a silent default that could brick an
    // existing deployment's PGR search on the next redeploy.
    @Value("${pgr.abac.strict-mode:false}")
    private boolean abacStrictMode;

    //HRMS
    @Value("${egov.hrms.host}")
    private String hrmsHost;

    @Value("${egov.hrms.search.endpoint}")
    private String hrmsEndPoint;

    // Display-only employee working-context classification. Deployments can map their own
    // functional role codes to the three product-level contexts without a service code change.
    //
    // GRO is not a resolver. It routes a complaint and can reject it; once assigned, the
    // complaint belongs to PGR_LME, which is the only role the canonical workflow authorizes
    // on PENDINGATLME. Listing GRO here made the working-context header label a grievance
    // officer "Resolver" (#2125), because the context wins over the role's own name.
    // No inline fallback: application.properties is always on the classpath, so a default
    // here could never take effect and would only be a second place to keep in sync.
    @Value("#{'${pgr.employee.context.resolver-role-codes}'.split(',')}")
    private List<String> employeeContextResolverRoleCodes;

    @Value("#{'${pgr.employee.context.citizen-role-codes:CITIZEN}'.split(',')}")
    private List<String> employeeContextCitizenRoleCodes;

    @Value("#{'${pgr.employee.context.admin-role-codes:PGR_ADMIN,SUPERUSER,MDMS_ADMIN,HRMS_ADMIN,STADMIN,SUPERVISOR,PGR_SUPERVISOR}'.split(',')}")
    private List<String> employeeContextAdminRoleCodes;

    //Notification
    @Value("${egov.user.event.notification.enabled}")
    private Boolean isUserEventsNotificationEnabled;

    @Value("${notification.sms.enabled}")
    private Boolean isSMSEnabled;

    @Value("${egov.localization.statelevel}")
    private Boolean isLocalizationStateLevel;

    @Value("${egov.localization.host}")
    private String localizationHost;

    @Value("${egov.localization.context.path}")
    private String localizationContextPath;

    @Value("${egov.localization.search.endpoint}")
    private String localizationSearchEndpoint;

    @Value("${kafka.topics.notification.sms}")
    private String smsNotifTopic;

    @Value("${egov.usr.events.create.topic}")
    private String saveUserEventsTopic;

    @Value("${mseva.mobile.app.download.link}")
    private String mobileDownloadLink;

    @Value("${egov.url.shortner.host}")
    private String urlShortnerHost;

    @Value("${egov.url.shortner.endpoint}")
    private String urlShortnerEndpoint;

    @Value("#{${egov.ui.app.host.map}}")
    private Map<String, String> uiAppHostMap;

    @Value("${egov.pgr.events.rate.link}")
    private String rateLink;

    @Value("${egov.pgr.events.reopen.link}")
    private String reopenLink;

    @Value("${egov.usr.events.rate.code}")
    private String rateCode;

    @Value("${egov.usr.events.reopen.code}")
    private String reopenCode;



    //Allowed Search Parameters
    @Value("${citizen.allowed.search.params}")
    private String allowedCitizenSearchParameters;

    @Value("${employee.allowed.search.params}")
    private String allowedEmployeeSearchParameters;

    //Sources
    @Value("${allowed.source}")
    private String allowedSource;


    // Migration
    @Value("${persister.save.transition.wf.topic}")
    private String workflowSaveTopic;

    @Value("${persister.save.transition.wf.migration.topic}")
    private String batchWorkflowSaveTopic;

    @Value("${pgr.business.level.sla}")
    private Long businessLevelSla;

    @Value("${egov.dynamicdata.period}")
    private String numberOfDays;

    @Value("${egov.complaints.category}")
    private String complaintTypes;


    // central-instance configs

    @Value("${state.level.tenantid.length}")
    private Integer stateLevelTenantIdLength;

    // ---- analytics config caches ----

    /**
     * Fallback for {@code pgr.analytics.config-cache-ttl-ms} when the bean is built
     * outside Spring (hand-constructed/mocked in tests) and the field is null. 5 minutes.
     */
    public static final long DEFAULT_ANALYTICS_CONFIG_CACHE_TTL_MS = 5 * 60_000L;

    /**
     * The ONE TTL for every analytics in-memory config cache — recordCount in
     * AnalyticsService and departmentScoping in KpiCatalogService both read THIS
     * property; per-file hardcoded TTLs are not allowed (#1282 review).
     */
    @Value("${pgr.analytics.config-cache-ttl-ms:300000}")
    private Long analyticsConfigCacheTtlMs;

    @Value("${is.environment.central.instance}")
    private Boolean isEnvironmentCentralInstance;

    @Value("${pgr.validate.dept.enabled}")
    private Boolean isValidateDeptEnabled;

    @Value("${egov.boundary.host}")
    private String boundaryHost;

    @Value("${egov.boundary.search.url}")
    private String boundarySearchEndpoint;

    @Value("${egov.boundary.relationship.search.url}")
    private String boundaryRelationshipSearchEndpoint;

    @Value("${pgr.kafka.create.inbox.topic}")
    private String inboxCreateTopic;

    @Value("${pgr.kafka.update.inbox.topic}")
    private String inboxUpdateTopic;

    @Value("${kafka.topics.complaints.domain.events:complaints.domain.events}")
    private String complaintsDomainEventsTopic;

    @Value("${complaints.domain.events.enabled:true}")
    private Boolean isComplaintsDomainEventEnabled;

    @Value("${complaints.domain.events.default.locale:en_IN}")
    private String complaintsDomainEventDefaultLocale;

    // Visibility (V1 Step-2 reportee core) — deploy-level kill switch plus
    // resolver defaults; the per-tenant switch is MDMS InboxVisibilityConfig.
    //
    // WHERE OPERATORS SET THESE (Ansible/compose setup):
    //  - pgr.visibility.enabled maps to the PGR_VISIBILITY_ENABLED env var,
    //    surfaced in the pgr-services env block of
    //    local-setup/docker-compose.egov-digit.yaml (deploy-wide default).
    //  - Per-tenant/box overrides go in the per-tenant compose overlay
    //    local-setup/docker-compose.<inventory_hostname>.yml, which the
    //    Ansible playbook includes in every compose invocation when present.
    //  - The remaining pgr.visibility.* knobs follow Spring relaxed binding
    //    (e.g. pgr.visibility.team.fanout.max -> PGR_VISIBILITY_TEAM_FANOUT_MAX)
    //    and can be set the same two ways; none are required — the defaults
    //    below apply otherwise.
    //  - Per-tenant FEATURE enablement (and the client->server cutover) is
    //    NOT env config: it lives in MDMS RAINMAKER-PGR.InboxVisibilityConfig
    //    (`enabled` / `serverSide`), editable at runtime via the configurator.
    @Value("${pgr.visibility.enabled:false}")
    private Boolean visibilityEnabled;

    @Value("${pgr.visibility.reportee.depth.default:1}")
    private Integer visibilityReporteeDepthDefault;

    @Value("#{'${pgr.visibility.unassigned.states:PENDINGFORASSIGNMENT,PENDINGFORREASSIGNMENT}'.split(',')}")
    private java.util.List<String> visibilityUnassignedStates;

    @Value("${pgr.visibility.team.fanout.max:25}")
    private Integer visibilityTeamFanoutMax;

    // Config-driven notifications (RAINMAKER-PGR.NotificationRouting / NotificationTemplate)
    @Value("${pgr.notification.config.driven:false}")
    private Boolean notificationConfigDriven;

    @Value("${pgr.notification.default.locale:en_IN}")
    private String notificationDefaultLocale;

    @Value("${pgr.notification.rolepool.page.size:100}")
    private Integer notificationRolePoolPageSize;

    @Value("${pgr.notification.rolepool.max.pages:10}")
    private Integer notificationRolePoolMaxPages;

    @Value("${pgr.notification.mdms.cache.ttl.ms:60000}")
    private Long notificationMdmsCacheTtlMs;

    // Escalation
    @Value("${pgr.escalation.enabled}")
    private Boolean escalationEnabled;

    @Value("${pgr.escalation.interval.ms}")
    private Long escalationIntervalMs;

    @Value("${pgr.escalation.batch.size}")
    private Integer escalationBatchSize;

    @Value("${pgr.escalation.default.sla.ms}")
    private Long escalationDefaultSlaMs;

    @Value("${pgr.escalation.max.depth}")
    private Integer escalationMaxDepth;

    @Value("${pgr.escalation.lock.pool.size:4}")
    private Integer escalationLockPoolSize;

    // Record-level authorization (#2846): who may act on a complaint through _update, and which
    // complaints an employee may read through _chronology. Off by default so deploying the image
    // changes nothing until an operator turns it on per environment.
    @Value("${pgr.complaint.authorization.enabled:false}")
    private Boolean complaintAuthorizationEnabled;

    // With authorization on, roles that may take the listed actions on a complaint assigned to someone else
    // when it is inside their search scope: the area's GRO pulling a complaint back from an LME who is not
    // their reportee. Per action, so a role held alongside PGR_LME never reopens RESOLVE/REJECT.
    @Value("#{'${pgr.complaint.authorization.scoped.roles:GRO}'.split(',')}")
    private List<String> complaintAuthorizationScopedRoles;

    @Value("#{'${pgr.complaint.authorization.scoped.actions:REASSIGN}'.split(',')}")
    private List<String> complaintAuthorizationScopedActions;

    @Value("${pgr.escalation.lock.connection.timeout.ms:30000}")
    private Long escalationLockConnectionTimeoutMs;

    @Value("#{'${pgr.escalation.eligible.statuses:PENDINGATLME}'.split(',')}")
    private java.util.List<String> escalationEligibleStatuses;

    @Value("${pgr.escalation.kafka.topic}")
    private String escalationKafkaTopic;

    // Dashboard
    @Value("${pgr.dashboard.refresh.enabled:true}")
    private Boolean dashboardRefreshEnabled;

    @Value("${pgr.dashboard.refresh.interval.ms:300000}")
    private Long dashboardRefreshIntervalMs;

    // Encryption (egov-enc-service) — no keyId; resolved by tenantId inside the service
    @Value("${egov.enc.host:http://egov-enc-service:1234}")
    private String encHost;

    @Value("${egov.enc.encrypt.endpoint:/egov-enc-service/crypto/v1/_encrypt}")
    private String encEncryptEndpoint;

    @Value("${egov.enc.decrypt.endpoint:/egov-enc-service/crypto/v1/_decrypt}")
    private String encDecryptEndpoint;

}
