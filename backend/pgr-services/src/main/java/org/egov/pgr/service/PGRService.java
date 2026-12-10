package org.egov.pgr.service;


import com.jayway.jsonpath.JsonPath;
import lombok.extern.slf4j.Slf4j;
import org.egov.common.contract.request.RequestInfo;
import org.egov.common.contract.request.User;
import org.egov.pgr.policy.PgrSearchScope;
import org.egov.pgr.config.PGRConfiguration;
import org.egov.pgr.policy.AccessPolicyRegistry;
import org.egov.pgr.policy.FieldVisibilityService;
import org.egov.pgr.policy.SearchAccessPolicyService;
import org.egov.pgr.producer.Producer;
import org.egov.pgr.repository.PGRRepository;
import org.egov.pgr.util.MDMSUtils;
import org.egov.pgr.util.PGRUtils;
import org.egov.pgr.validator.ServiceRequestValidator;
import org.egov.pgr.web.models.ComplaintTemplateTypeConfig;
import org.egov.pgr.web.models.ExtendedAttributes;
import org.egov.pgr.web.models.Service;
import org.egov.pgr.web.models.ServiceWrapper;
import org.egov.pgr.web.models.RequestSearchCriteria;
import org.egov.pgr.web.models.ServiceRequest;
import org.egov.tracer.model.CustomException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.util.CollectionUtils;

import java.util.*;

import static org.egov.pgr.util.PGRConstants.MDMS_DEPARTMENT_SEARCH;
import static org.egov.pgr.util.PGRConstants.MDMS_SERVICENAME_SEARCH;
import static org.egov.pgr.util.PGRConstants.ROLE_CONFIDENTIAL_VIEWER;
import static org.egov.pgr.util.PGRConstants.MASK_SENTINEL;

import java.util.stream.Collectors;

@Slf4j
@org.springframework.stereotype.Service
public class PGRService {



    private EnrichmentService enrichmentService;

    private UserService userService;

    private WorkflowService workflowService;

    private ServiceRequestValidator validator;

    private Producer producer;

    private PGRConfiguration config;

    private PGRRepository repository;

    private MDMSUtils mdmsUtils;


    private PGRUtils pgrUtils;

    private ExtendedAttributesValidationService extendedAttributesValidationService;

    private EncryptionDecryptionService encryptionDecryptionService;

    private SearchAccessPolicyService searchAccessPolicyService;

    private FieldVisibilityService fieldVisibilityService;

    private EscalationService escalationService;

    private EscalationLockManager escalationLockManager;

    @Autowired
    public PGRService(EnrichmentService enrichmentService, UserService userService, WorkflowService workflowService,
                      ServiceRequestValidator validator, Producer producer,
                      PGRConfiguration config, PGRRepository repository, MDMSUtils mdmsUtils,
                      PGRUtils pgrUtils,
                      ExtendedAttributesValidationService extendedAttributesValidationService,
                      EncryptionDecryptionService encryptionDecryptionService,
                      SearchAccessPolicyService searchAccessPolicyService,
                      FieldVisibilityService fieldVisibilityService,
                      EscalationService escalationService,
                      EscalationLockManager escalationLockManager) {
        this.enrichmentService = enrichmentService;
        this.userService = userService;
        this.workflowService = workflowService;
        this.validator = validator;
        this.producer = producer;
        this.config = config;
        this.repository = repository;
        this.mdmsUtils = mdmsUtils;
        this.pgrUtils = pgrUtils;
        this.extendedAttributesValidationService = extendedAttributesValidationService;
        this.encryptionDecryptionService = encryptionDecryptionService;
        this.searchAccessPolicyService = searchAccessPolicyService;
        this.fieldVisibilityService = fieldVisibilityService;
        this.escalationService = escalationService;
        this.escalationLockManager = escalationLockManager;
    }


    /**
     * Creates a complaint in the system
     * @param request The service request containg the complaint information
     * @return
     */
	public ServiceRequest create(ServiceRequest request) {
		String tenantId = request.getService().getTenantId();
		Object mdmsData = mdmsUtils.mDMSCall(request);
		validator.validateCreate(request, mdmsData);
		enrichmentService.enrichCreateRequest(request);
		escalationService.prepareCreate(request.getService());

		Service service = request.getService();

		Map<String, Object> existing = pgrUtils.extractAdditionalDetails(service.getAdditionalDetail());
		Map<String, Object> backend = new HashMap<>();
		backend.put("department", getDepartmentFromMDMS(request, mdmsData));
		backend.put("serviceName", getServiceNameFromMDMS(request, mdmsData));
		Map<String, Object> merged = pgrUtils.deepMerge(existing, backend);
		service.setAdditionalDetail(merged);

		// Extended attributes: validate → encrypt → sync contact details to User Service
		ExtendedAttributes ext = service.getExtendedAttributes();
		ComplaintTemplateTypeConfig cfg = null;
		ExtendedAttributes plainExt = null;
		EnrichmentService.UserContactDetails pendingContact = null;
		if (ext != null) {
			if (ext.getIsConfidential() == null) ext.setIsConfidential(false);
			cfg = mdmsUtils.fetchComplaintTemplateTypeConfig(
					request.getRequestInfo(), tenantId, ext.getCaseRelatedTo());
			if (cfg == null)
				throw new CustomException("INVALID_CASE_RELATED_TO",
						"No MDMS config found for caseRelatedTo: " + ext.getCaseRelatedTo());
			extendedAttributesValidationService.validate(ext, cfg, service);
			plainExt = ext.copy(); // snapshot before encrypt — avoids decrypt round-trip for response
			service.setExtendedAttributes(
					encryptionDecryptionService.encrypt(ext, cfg, tenantId));
			pendingContact = enrichmentService.detachUserContactDetails(request);
			enrichmentService.syncUserContactDetails(request, pendingContact);
		}

		workflowService.updateWorkflowStatus(request);


		producer.push(tenantId, config.getCreateTopic(), request);
		producer.push(tenantId, config.getInboxCreateTopic(), request);

		if (plainExt != null)
			service.setExtendedAttributes(plainExt);

		return request;
	}


    /**
     * Searches the complaints in the system based on the given criteria
     * @param requestInfo The requestInfo of the search call
     * @param criteria The search criteria containg the params on which to search
     * @return
     */
    public List<ServiceWrapper> search(RequestInfo requestInfo, RequestSearchCriteria criteria){
        validator.validateSearch(requestInfo, criteria);

        enrichmentService.enrichSearchRequest(requestInfo, criteria);

        if(criteria.isEmpty())
            return new ArrayList<>();

        if(criteria.getMobileNumber()!=null && CollectionUtils.isEmpty(criteria.getUserIds()))
            return new ArrayList<>();

        String tenantIdForScope = criteria.getTenantId() != null ? criteria.getTenantId() : requestInfo.getUserInfo().getTenantId();
        PgrSearchScope resolvedScope = searchAccessPolicyService.resolveScope(requestInfo, tenantIdForScope, config.getStateLevelTenantIdLength());
        Set<String> ownAssigned = ownAssigned(requestInfo, tenantIdForScope, resolvedScope);
        PgrSearchScope scope = withOwnAssigned(resolvedScope, ownAssigned);

        if (criteria.getAssignee() != null) {
            Set<String> serviceRequestIds = assignedTo(requestInfo, criteria, ownAssigned);
            if (serviceRequestIds.isEmpty()) {
                return new ArrayList<>();
            }
            criteria.setServiceRequestIds(serviceRequestIds);
        }

        criteria.setIsPlainSearch(false);

        List<ServiceWrapper> serviceWrappers = repository.getServiceWrappers(criteria, scope);

        if(CollectionUtils.isEmpty(serviceWrappers))
            return new ArrayList<>();;

        serviceWrappers = searchAccessPolicyService.enforce(requestInfo, tenantIdForScope, scope, serviceWrappers);

        if(CollectionUtils.isEmpty(serviceWrappers))
            return new ArrayList<>();

        userService.enrichUsers(serviceWrappers, requestInfo);
        List<ServiceWrapper> enrichedServiceWrappers = workflowService.enrichWorkflow(requestInfo,serviceWrappers);

        String tenantIdForMdms = criteria.getTenantId() != null ? criteria.getTenantId()
                : (requestInfo.getUserInfo() != null ? requestInfo.getUserInfo().getTenantId() : null);
        Map<String, ComplaintTemplateTypeConfig> configCache = buildConfigCache(requestInfo, tenantIdForMdms, enrichedServiceWrappers);
        applyDecryptOrMask(enrichedServiceWrappers, requestInfo, configCache);
        fieldVisibilityService.apply(requestInfo, tenantIdForScope, scope,
                AccessPolicyRegistry.PGR_REQUEST_SEARCH_URL, "complaint", enrichedServiceWrappers);

        // NOTE: do not re-sort enrichedServiceWrappers here. It used to be
        // regrouped into a createdTime-descending TreeMap unconditionally,
        // which silently discarded whatever ORDER BY
        // PGRQueryBuilder.addOrderByClause built from criteria.sortBy/sortOrder
        // (locality/applicationStatus/serviceRequestId/sla) — every inbox
        // column-header sort landed on this endpoint and always came back in
        // createdTime-descending order regardless of what was requested
        // (issue #922). The query builder already defaults to
        // "ORDER BY ser_createdtime DESC" when no sortBy is given, so trusting
        // the DB's order here preserves that default while finally letting an
        // explicit sortBy take effect.
        return enrichedServiceWrappers;
    }


    /**
     * Updates a complaint through the normal validation, workflow, persistence,
     * inbox, domain-event, and notification pipeline.
     * @param request The request containing the complaint to be updated
     * @return
     */
    public ServiceRequest update(ServiceRequest request){
        return updateWithEscalationLock(request, false);
    }

    /** Scheduler entry point: same update pipeline, with unchanged encrypted fields preserved. */
    public ServiceRequest updateAutomaticEscalation(ServiceRequest request) {
        return updateWithEscalationLock(request, true);
    }

    private ServiceRequest updateWithEscalationLock(ServiceRequest request, boolean automaticEscalation) {
        boolean escalation = request.getWorkflow() != null
                && org.egov.pgr.util.PGRConstants.ESCALATE.equalsIgnoreCase(request.getWorkflow().getAction());
        if (!escalation) {
            return updateInternal(request, false);
        }
        Service service = request.getService();
        return escalationLockManager.withComplaintLock(service.getTenantId(), service.getId(),
                () -> updateInternal(request, automaticEscalation));
    }

    private ServiceRequest updateInternal(ServiceRequest request, boolean automaticEscalation) {
        String tenantId = request.getService().getTenantId();
        Object mdmsData = mdmsUtils.mDMSCall(request);
        Service persistedService = validator.validateUpdate(request, mdmsData);
        if (automaticEscalation) {
            escalationService.prepareUpdate(request, persistedService, true);
        } else {
            escalationService.prepareUpdate(request, persistedService);
        }
        enrichmentService.enrichUpdateRequest(request);

        Service updateService = request.getService();
		Map<String, Object> existing = pgrUtils.extractAdditionalDetails(updateService.getAdditionalDetail());
		Map<String, Object> backend = new HashMap<>();
		Object clientDept = existing.get("department");
        if (clientDept == null || (clientDept instanceof String s && (s.isBlank() || s.equalsIgnoreCase("NA")))) {
            backend.put("department", getDepartmentFromMDMS(request, mdmsData));
        }
		backend.put("serviceName", getServiceNameFromMDMS(request, mdmsData));
		Map<String, Object> merged = pgrUtils.deepMerge(existing, backend);
		updateService.setAdditionalDetail(merged);

		// Extended attributes: validate → re-encrypt → sync contact details to User Service
		ExtendedAttributes updatedExt = updateService.getExtendedAttributes();
		ComplaintTemplateTypeConfig cfg = null;
		ExtendedAttributes plainExt = null;
		EnrichmentService.UserContactDetails pendingContact = null;
		if (updatedExt != null && !automaticEscalation) {
			if (updatedExt.getIsConfidential() == null) updatedExt.setIsConfidential(false);
			cfg = mdmsUtils.fetchComplaintTemplateTypeConfig(
					request.getRequestInfo(), tenantId, updatedExt.getCaseRelatedTo());
			if (cfg == null)
				throw new CustomException("INVALID_CASE_RELATED_TO",
						"No MDMS config found for caseRelatedTo: " + updatedExt.getCaseRelatedTo());
			restoreMaskedPlaceholders(updatedExt, updateService.getId(), tenantId, cfg);
			extendedAttributesValidationService.validate(updatedExt, cfg, updateService);
			plainExt = updatedExt.copy(); // snapshot before encrypt — avoids decrypt round-trip for response
			// A restored value may be real confidential data the caller isn't cleared to see —
			// persist it correctly either way, but don't leak it back in this response.
			if (updatedExt.getIsConfidentialSafe() && !isAuthorizedForConfidential(request.getRequestInfo(), updateService, cfg))
				encryptionDecryptionService.maskAll(plainExt);
			updateService.setExtendedAttributes(
					encryptionDecryptionService.encrypt(updatedExt, cfg, tenantId));
			pendingContact = enrichmentService.detachUserContactDetails(request);
			enrichmentService.syncUserContactDetails(request, pendingContact);
		}

        workflowService.updateWorkflowStatus(request);

        producer.push(tenantId, config.getUpdateTopic(), request);
        producer.push(tenantId, config.getInboxUpdateTopic(), request);
        if (request.getWorkflow() != null
                && org.egov.pgr.util.PGRConstants.ESCALATE.equalsIgnoreCase(request.getWorkflow().getAction())) {
            producer.push(tenantId, config.getEscalationKafkaTopic(),
                    escalationService.buildEscalationEvent(request));
        }

		if (plainExt != null)
			updateService.setExtendedAttributes(plainExt);

        return request;
    }

    /**
     * Returns the total number of comaplaints matching the given criteria
     * @param requestInfo The requestInfo of the search call
     * @param criteria The search criteria containg the params for which count is required
     * @return
     */
    public Integer count(RequestInfo requestInfo, RequestSearchCriteria criteria){

        // Mirrors search()'s guards. The tenant and ownership predicates in PGRQueryBuilder are
        // conditional, so an unfiltered criteria does not narrow the count — it removes the filter.
        // Validate before scoping, as search() does: scoping clears mobileNumber for a pure citizen,
        // which would otherwise hide that param from the allowed-params check.
        validator.validateSearch(requestInfo, criteria);

        // CCRS #1071: /_count shares RequestSearchCriteria and PGRQueryBuilder with /_search, so it
        // needs the same record-level ownership scoping — otherwise a citizen counts every complaint
        // in the tenant, and can use serviceRequestId/ids as an existence oracle for other citizens'
        // complaints. Only the scoping half of the enrichment applies here: the count query wraps the
        // search query including its LIMIT, so applying the pagination defaults would cap the count.
        // Applied before the early returns below so ownership is pinned on every path that queries.
        enrichmentService.scopeSearchCriteria(requestInfo, criteria);

        if(criteria.isEmpty())
            return 0;

        // A mobileNumber that resolved to no user must count 0, not fall through to an unscoped
        // count: an empty userIds drops the ownership clause entirely.
        if(criteria.getMobileNumber()!=null && CollectionUtils.isEmpty(criteria.getUserIds()))
            return 0;

        String tenantIdForScope = criteria.getTenantId() != null ? criteria.getTenantId() : requestInfo.getUserInfo().getTenantId();
        PgrSearchScope resolvedScope = searchAccessPolicyService.resolveScope(requestInfo, tenantIdForScope, config.getStateLevelTenantIdLength());
        Set<String> ownAssigned = ownAssigned(requestInfo, tenantIdForScope, resolvedScope);
        PgrSearchScope scope = withOwnAssigned(resolvedScope, ownAssigned);

        // Mirror search()'s assignee handling: resolve the assignee to
        // serviceRequestIds via workflow before counting. Without this the
        // assignee param was silently ignored on _count, so count and search
        // disagreed for assignee-scoped queries (e.g. the My-tab badge).
        if (criteria.getAssignee() != null) {
            Set<String> serviceRequestIds = assignedTo(requestInfo, criteria, ownAssigned);
            if (CollectionUtils.isEmpty(serviceRequestIds)) {
                return 0;
            }
            criteria.setServiceRequestIds(serviceRequestIds);
        }

        criteria.setIsPlainSearch(false);
        Integer count = repository.getCount(criteria, scope);
        return count;
    }


    /**
     * The caller's currently-assigned complaints, for the exception that keeps them visible to a
     * department/jurisdiction-restricted employee whatever their scope — e.g. a GRO routing a
     * ward-B complaint to a ward-A LME. Resolved exactly like the "My" assignee filter
     * ({@link WorkflowService#getServiceRequestIdsByAssignee}: who currently holds it, read from
     * workflow history, bounded newest-first). Workflow matches the tenant exactly, so a
     * state-level search gets no exception; search the city tenant.
     *
     * @return null when the exception does not apply — deny-all decisions, citizens, non-employees
     *         and unrestricted scopes — or when workflow fails, so the scope stays as it was (no
     *         exception, never a wider one); otherwise the (possibly empty) set.
     */
    private Set<String> ownAssigned(RequestInfo requestInfo, String tenantId, PgrSearchScope scope) {
        if (scope == null || scope == PgrSearchScope.UNRESTRICTED || scope.denyAll || scope.citizenUuid != null
                || !scope.restrictsDepartmentOrJurisdiction())
            return null;
        User user = requestInfo == null ? null : requestInfo.getUserInfo();
        if (user == null || user.getUuid() == null || !"EMPLOYEE".equalsIgnoreCase(user.getType()))
            return null;
        try {
            return workflowService.getServiceRequestIdsByAssignee(requestInfo, tenantId, user.getUuid());
        } catch (Exception e) {
            log.warn("PGRService: could not resolve own-assigned complaints for uuid={} tenant={} — searching without them: {}",
                    user.getUuid(), tenantId, e.getMessage());
            return null;
        }
    }

    /** The scope plus the own-assigned exception. Never touches the tenant or citizen-self axes. */
    private static PgrSearchScope withOwnAssigned(PgrSearchScope scope, Set<String> ownAssigned) {
        return CollectionUtils.isEmpty(ownAssigned) ? scope : scope.withOwnAssigned(ownAssigned);
    }

    /**
     * Complaint ids for the assignee filter. When the filter is the caller themself (the "My" tab)
     * and their own-assigned set was already resolved for this request, that is the same workflow
     * query at the same tenant, so reuse it instead of asking workflow twice.
     */
    private Set<String> assignedTo(RequestInfo requestInfo, RequestSearchCriteria criteria, Set<String> callerOwnAssigned) {
        User user = requestInfo.getUserInfo();
        if (callerOwnAssigned != null && user != null && criteria.getAssignee().equals(user.getUuid()))
            return callerOwnAssigned;
        String tenantId = criteria.getTenantId() != null ? criteria.getTenantId()
                : (user != null ? user.getTenantId() : null);
        return workflowService.getServiceRequestIdsByAssignee(requestInfo, tenantId, criteria.getAssignee());
    }

    public List<ServiceWrapper> plainSearch(RequestInfo requestInfo, RequestSearchCriteria criteria) {
        validator.validatePlainSearch(requestInfo, criteria);

        criteria.setIsPlainSearch(true);

        if(criteria.getLimit()==null)
            criteria.setLimit(config.getDefaultLimit());

        if(criteria.getOffset()==null)
            criteria.setOffset(config.getDefaultOffset());

        if(criteria.getLimit()!=null && criteria.getLimit() > config.getMaxLimit())
            criteria.setLimit(config.getMaxLimit());

        List<ServiceWrapper> serviceWrappers = repository.getServiceWrappers(criteria);

        if(CollectionUtils.isEmpty(serviceWrappers)){
            return new ArrayList<>();
        }

        userService.enrichUsers(serviceWrappers, requestInfo);
        List<ServiceWrapper> enrichedServiceWrappers = workflowService.enrichWorkflow(requestInfo, serviceWrappers);

        // The MDMS tenant decides whose ComplaintTemplateTypeConfig gates decryption, so it must be
        // a tenant validatePlainSearch admitted: tenantId when supplied, otherwise one of the
        // requested tenantIds (the smallest, so the choice is stable). Never the caller's home
        // tenant — an allowed role held elsewhere makes that tenant unrelated to the results.
        String tenantIdForMdms = criteria.getTenantId() != null ? criteria.getTenantId()
                : Collections.min(criteria.getTenantIds());
        Map<String, ComplaintTemplateTypeConfig> configCache = buildConfigCache(requestInfo, tenantIdForMdms, enrichedServiceWrappers);
        applyDecryptOrMask(enrichedServiceWrappers, requestInfo, configCache);

        // Who may call plainSearch, and for which tenants, is decided up front by
        // ServiceRequestValidator.validatePlainSearch (allowed roles + the tenants those roles are
        // held in). Within the tenants it admits, plainSearch stays record-level unrestricted (see
        // PGRRepository/PGRQueryBuilder — no scope threaded into the query) AND, deliberately,
        // unrestricted at the field-visibility level too:
        // _plainsearch is a distinct endpoint from _search and must not reuse _search's
        // ACCESSCONTROL-ACTIONS-TEST action/policy (id 2008) for field masking here — that policy's
        // scope/attributes were authored for _search's semantics, not this endpoint's. If
        // _plainsearch needs field-level masking, it needs its own action + policy end-to-end
        // (row AND field), not a borrowed one.

        Map<Long, List<ServiceWrapper>> sortedWrappers = new TreeMap<>(Collections.reverseOrder());
        for(ServiceWrapper svc : enrichedServiceWrappers){
            if(sortedWrappers.containsKey(svc.getService().getAuditDetails().getCreatedTime())){
                sortedWrappers.get(svc.getService().getAuditDetails().getCreatedTime()).add(svc);
            }else{
                List<ServiceWrapper> serviceWrapperList = new ArrayList<>();
                serviceWrapperList.add(svc);
                sortedWrappers.put(svc.getService().getAuditDetails().getCreatedTime(), serviceWrapperList);
            }
        }
        List<ServiceWrapper> sortedServiceWrappers = new ArrayList<>();
        for(Long createdTimeDesc : sortedWrappers.keySet()){
            sortedServiceWrappers.addAll(sortedWrappers.get(createdTimeDesc));
        }
        return sortedServiceWrappers;
    }


	public Map<String, Integer> getDynamicData(String tenantId) {
		
		Map<String,Integer> dynamicData = repository.fetchDynamicData(tenantId);

		return dynamicData;
	}


	public int getComplaintTypes() {
		
		return Integer.valueOf(config.getComplaintTypes());
	}

    private boolean hasAnyRole(RequestInfo requestInfo, List<String> roleCodes) {
        if (requestInfo == null || requestInfo.getUserInfo() == null
                || requestInfo.getUserInfo().getRoles() == null) return false;
        return requestInfo.getUserInfo().getRoles().stream()
                .anyMatch(r -> roleCodes.contains(r.getCode()));
    }

    /** Fetches ComplaintTemplateTypeConfig per distinct caseRelatedTo in the result set. */
    private Map<String, ComplaintTemplateTypeConfig> buildConfigCache(
            RequestInfo requestInfo, String tenantId, List<ServiceWrapper> wrappers) {
        if (tenantId == null) return Collections.emptyMap();
        Set<String> categoryTypes = wrappers.stream()
                .map(w -> w.getService().getExtendedAttributes())
                .filter(Objects::nonNull)
                .map(ExtendedAttributes::getCaseRelatedTo)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<String, ComplaintTemplateTypeConfig> cache = new HashMap<>();
        for (String cat : categoryTypes) {
            ComplaintTemplateTypeConfig cfg = mdmsUtils.fetchComplaintTemplateTypeConfig(requestInfo, tenantId, cat);
            if (cfg != null) cache.put(cat, cfg);
        }
        return cache;
    }

    /**
     * Clients that fetched a complaint while it was masked (e.g. a transient MDMS lookup
     * failure, or the citizen UI caching a stale view) may echo the "****" sentinel back
     * on a later update — the citizen RATE flow resubmits the whole cached service object.
     * Restore the currently-stored value for any field the client sends back as the
     * sentinel, so a masked placeholder never permanently overwrites real data.
     */
    private void restoreMaskedPlaceholders(ExtendedAttributes updatedExt, String serviceId, String tenantId,
                                            ComplaintTemplateTypeConfig cfg) {
        boolean hasMasked = updatedExt.getDynamicFields().values().stream().anyMatch(MASK_SENTINEL::equals);
        if (!hasMasked) return;

        RequestSearchCriteria criteria = RequestSearchCriteria.builder()
                .ids(Collections.singleton(serviceId)).tenantId(tenantId).build();
        criteria.setIsPlainSearch(false);
        List<ServiceWrapper> existing = repository.getServiceWrappers(criteria);
        if (CollectionUtils.isEmpty(existing)) return;

        ExtendedAttributes existingExt = existing.get(0).getService().getExtendedAttributes();
        if (existingExt == null) return;

        // existingExt's x-security fields are ciphertext at rest — decrypt before copying
        // back, otherwise validation runs on ciphertext and encrypt() double-encrypts it.
        encryptionDecryptionService.decrypt(existingExt, cfg);

        for (String key : new ArrayList<>(updatedExt.getDynamicFields().keySet())) {
            if (!MASK_SENTINEL.equals(updatedExt.getField(key))) continue;
            Object existingValue = existingExt.getField(key);
            if (existingValue == null) {
                updatedExt.removeField(key);
            } else if (MASK_SENTINEL.equals(existingValue)) {
                // decrypt() falls back to the sentinel on failure (e.g. enc-service down) —
                // treating that as a real value would persist "****" as if it were genuine,
                // the exact corruption this method exists to prevent. Fail closed instead.
                throw new CustomException("MASK_RESTORE_FAILED",
                        "Could not recover the original value for field '" + key
                                + "'; rejecting update to avoid persisting a placeholder.");
            } else {
                updatedExt.putField(key, existingValue);
            }
        }
    }

    /**
     * Decrypts or masks extendedAttributes for each wrapper.
     * All-or-nothing: confidential + no viewer role → maskAll. Creator always decrypts.
     * If MDMS config is gone for a confidential complaint, mask to avoid leaking ciphertext.
     */
    private void applyDecryptOrMask(List<ServiceWrapper> wrappers, RequestInfo requestInfo,
                                     Map<String, ComplaintTemplateTypeConfig> configCache) {
        for (ServiceWrapper wrapper : wrappers) {
            Service svc = wrapper.getService();
            if (svc.getExtendedAttributes() == null) continue;
            ComplaintTemplateTypeConfig cfg = configCache.get(svc.getExtendedAttributes().getCaseRelatedTo());
            if (cfg == null) {
                if (svc.getExtendedAttributes().getIsConfidentialSafe())
                    encryptionDecryptionService.maskAll(svc.getExtendedAttributes());
                continue;
            }
            if (svc.getExtendedAttributes().getIsConfidentialSafe() && !isAuthorizedForConfidential(requestInfo, svc, cfg)) {
                encryptionDecryptionService.maskAll(svc.getExtendedAttributes());
            } else {
                encryptionDecryptionService.decrypt(svc.getExtendedAttributes(), cfg);
            }
        }
    }

    /** Creator always qualifies; otherwise the caller needs one of cfg's allowed viewer roles. */
    private boolean isAuthorizedForConfidential(RequestInfo requestInfo, Service svc, ComplaintTemplateTypeConfig cfg) {
        String callerUuid = requestInfo.getUserInfo() != null ? requestInfo.getUserInfo().getUuid() : null;
        if (callerUuid != null && callerUuid.equals(svc.getAccountId())) return true;
        List<String> viewerRoles = !CollectionUtils.isEmpty(cfg.getAllowedViewerRoles())
                ? cfg.getAllowedViewerRoles() : List.of(ROLE_CONFIDENTIAL_VIEWER);
        return hasAnyRole(requestInfo, viewerRoles);
    }

    private String getDepartmentFromMDMS(ServiceRequest request, Object mdmsData) {

        String serviceCode = request.getService().getServiceCode();
        String jsonPath = MDMS_DEPARTMENT_SEARCH.replace("{SERVICEDEF}", serviceCode);

        try {
            List<String> departmentCodeList = JsonPath.read(mdmsData, jsonPath);

            if (departmentCodeList == null || departmentCodeList.isEmpty()) {
                log.warn("No department found in MDMS for service: {}. Defaulting to NA.", serviceCode);
                return "NA";
            }

            // Stored as the MDMS department CODE, not its display name: PGRQueryBuilder's
            // department scope filter and the assignment flow (PGRDetails.js stamping the
            // assignee's raw HRMS department code onto this same field) both compare against
            // the code, and HRMS employee assignments only ever carry the code.
            String departmentCode = departmentCodeList.get(0);
            if (departmentCode == null)
                return "NA";
            String normalized = departmentCode.trim();
            return normalized.isEmpty() || normalized.equalsIgnoreCase("NA") ? "NA" : normalized;
        } catch (Exception e) {
            log.warn("Failed to parse MDMS response for department lookup, service: {}. Defaulting to NA.", serviceCode, e);
            return "NA";
        }
    }

    private String getServiceNameFromMDMS(ServiceRequest request, Object mdmsData) {

        String serviceCode = request.getService().getServiceCode();
        String jsonPath = MDMS_SERVICENAME_SEARCH.replace("{SERVICEDEF}", serviceCode);

        try {
            List<String> names = JsonPath.read(mdmsData, jsonPath);

            if (names == null || names.isEmpty()) {
                log.warn("No service name found in MDMS for service: {}. Falling back to serviceCode.", serviceCode);
                return serviceCode;
            }

            return names.get(0);
        } catch (Exception e) {
            log.warn("Failed to parse MDMS response for service name lookup, service: {}. Falling back to serviceCode.", serviceCode, e);
            return serviceCode;
        }
    }

}
