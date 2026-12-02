package org.egov.pgr.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.egov.common.contract.request.RequestInfo;
import org.egov.common.contract.request.User;
import org.egov.pgr.config.PGRConfiguration;
import org.egov.pgr.policy.PgrSearchScope;
import org.egov.pgr.policy.SearchAccessPolicyService;
import org.egov.pgr.repository.PGRRepository;
import org.egov.pgr.repository.ServiceRequestRepository;
import org.egov.pgr.util.HRMSUtil;
import org.egov.pgr.util.Principals;
import org.egov.pgr.web.models.RequestInfoWrapper;
import org.egov.pgr.web.models.RequestSearchCriteria;
import org.egov.pgr.web.models.Service;
import org.egov.pgr.web.models.ServiceRequest;
import org.egov.pgr.web.models.ServiceWrapper;
import org.egov.pgr.web.models.workflow.ProcessInstance;
import org.egov.pgr.web.models.workflow.ProcessInstanceResponse;
import org.egov.tracer.model.CustomException;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Record-level authorization for complaints (#2846), behind {@code pgr.complaint.authorization.enabled}.
 *
 * <p>egov-workflow-v2 authorizes by role only: it never asks whether the caller has anything to do
 * with THIS complaint, so any employee holding PGR_LME could resolve any complaint in the tenant,
 * including one escalated away from them. pgr-services knows the complainant, the current assignee
 * and the caller's search scope, so the decision is made here, before the workflow transition.
 *
 * <p>Rules for {@code _update}:
 * <ul>
 *   <li>internal callers (SYSTEM user type or INTERNAL_MICROSERVICE_ROLE, e.g. the escalation
 *       scheduler): allowed;</li>
 *   <li>a citizen: only on their own complaint;</li>
 *   <li>an employee, complaint currently assigned: only the assignee, or someone above the assignee
 *       in the HRMS reportingTo chain. Department/area scope is not consulted here because escalation
 *       may legitimately route to a supervisor in another department. One exception, per action:
 *       a role in {@code pgr.complaint.authorization.scoped.roles} may take an action in
 *       {@code pgr.complaint.authorization.scoped.actions} when the complaint is inside their search
 *       scope (default GRO + REASSIGN: the area's GRO pulling a complaint back from a peer LME). Per
 *       action because officers often hold GRO alongside PGR_LME, and a role-wide exception would let
 *       the officer a complaint was escalated away from resolve it again;</li>
 *   <li>an employee, complaint unassigned (a queue state, or a terminal state): only when the
 *       complaint is inside their search scope — the same policy {@code request/_search} applies.
 *       The workflow's own role check still decides which actions they hold.</li>
 * </ul>
 */
@Slf4j
@Component
public class ComplaintAccessService {

    public static final String NOT_AUTHORIZED = "PGR_NOT_AUTHORIZED_FOR_COMPLAINT";

    private static final String INTERNAL_MICROSERVICE_ROLE = "INTERNAL_MICROSERVICE_ROLE";
    private static final String USER_TYPE_SYSTEM = "SYSTEM";

    // Bounds the reportingTo walk: deeper than any escalation ladder, and a guard against a
    // misconfigured HRMS chain that never ends.
    private static final int MAX_REPORTING_CHAIN_HOPS = 10;

    private final PGRConfiguration config;
    private final EnrichmentService enrichmentService;
    private final SearchAccessPolicyService searchAccessPolicyService;
    private final PGRRepository pgrRepository;
    private final WorkflowService workflowService;
    private final ServiceRequestRepository serviceRequestRepository;
    private final HRMSUtil hrmsUtil;
    private final Principals principals;
    private final ObjectMapper mapper;

    public ComplaintAccessService(PGRConfiguration config, EnrichmentService enrichmentService,
                                  SearchAccessPolicyService searchAccessPolicyService, PGRRepository pgrRepository,
                                  WorkflowService workflowService, ServiceRequestRepository serviceRequestRepository,
                                  HRMSUtil hrmsUtil, Principals principals, ObjectMapper mapper) {
        this.config = config;
        this.enrichmentService = enrichmentService;
        this.searchAccessPolicyService = searchAccessPolicyService;
        this.pgrRepository = pgrRepository;
        this.workflowService = workflowService;
        this.serviceRequestRepository = serviceRequestRepository;
        this.hrmsUtil = hrmsUtil;
        this.principals = principals;
        this.mapper = mapper;
    }

    public boolean isEnabled() {
        return Boolean.TRUE.equals(config.getComplaintAuthorizationEnabled());
    }

    /**
     * Refuses the update when the caller may not act on this complaint. A no-op while the flag is off.
     *
     * @param request the incoming update (its RequestInfo is the caller)
     * @param persistedService the complaint as stored — never the request body, which the caller controls
     */
    public void authorizeUpdate(ServiceRequest request, Service persistedService) {
        if (!isEnabled())
            return;
        String action = request.getWorkflow() == null ? null : request.getWorkflow().getAction();
        String refusal = refusalReason(request.getRequestInfo(), persistedService, action);
        if (refusal == null)
            return;
        User user = request.getRequestInfo() == null ? null : request.getRequestInfo().getUserInfo();
        log.warn("Refused {} on complaint {} by user {}: {}",
                action, persistedService.getServiceRequestId(), user == null ? null : user.getUuid(), refusal);
        throw new CustomException(NOT_AUTHORIZED, "You are not authorized to act on this complaint");
    }

    /** Why the caller may not act on the complaint, or null when they may. */
    String refusalReason(RequestInfo requestInfo, Service complaint, String action) {
        User user = requestInfo == null ? null : requestInfo.getUserInfo();
        if (user == null || user.getUuid() == null)
            return "no authenticated user";
        if (isInternal(user))
            return null;
        if (principals.isPureCitizen(requestInfo))
            return user.getUuid().equals(complaint.getAccountId()) ? null : "a citizen may act only on their own complaint";

        String tenantId = complaint.getTenantId();
        List<String> assignees = currentAssignees(complaint.getServiceRequestId(), tenantId, requestInfo);
        if (!assignees.isEmpty()) {
            if (assignees.contains(user.getUuid()) || isAboveInReportingChain(user.getUuid(), assignees, requestInfo, tenantId))
                return null;
            if (mayTakeScopedAction(user, action) && isVisible(requestInfo, complaint))
                return null;
            return "assigned to another employee, and the caller is not above them in the reportingTo chain";
        }
        return isVisible(requestInfo, complaint) ? null : "outside the caller's department/jurisdiction scope";
    }

    private boolean isVisible(RequestInfo requestInfo, Service complaint) {
        return visibleServiceRequestIds(requestInfo, complaint.getTenantId(), Collections.singleton(complaint.getServiceRequestId()))
                .contains(complaint.getServiceRequestId());
    }

    /** The caller holds a configured scoped role and the action is one of the configured scoped actions. */
    private boolean mayTakeScopedAction(User user, String action) {
        Set<String> actions = codes(config.getComplaintAuthorizationScopedActions());
        if (action == null || !actions.contains(action.trim().toUpperCase()))
            return false;
        Set<String> roles = codes(config.getComplaintAuthorizationScopedRoles());
        return user.getRoles() != null && user.getRoles().stream()
                .anyMatch(r -> r != null && r.getCode() != null && roles.contains(r.getCode().trim().toUpperCase()));
    }

    /** Upper-cased, trimmed, non-blank codes from a comma-split setting ("" splits to [""]). */
    private static Set<String> codes(List<String> values) {
        if (values == null)
            return Collections.emptySet();
        return values.stream().filter(v -> v != null && !v.isBlank()).map(v -> v.trim().toUpperCase())
                .collect(Collectors.toSet());
    }

    /**
     * The subset of {@code serviceRequestIds} the caller can see through {@code request/_search}:
     * the same ownership scoping, ABAC scope resolution and post-fetch policy check, without the
     * enrichment a search response needs.
     */
    public Set<String> visibleServiceRequestIds(RequestInfo requestInfo, String tenantId, Set<String> serviceRequestIds) {
        if (CollectionUtils.isEmpty(serviceRequestIds))
            return Collections.emptySet();
        RequestSearchCriteria criteria = new RequestSearchCriteria();
        criteria.setTenantId(tenantId);
        criteria.setServiceRequestIds(new HashSet<>(serviceRequestIds));
        enrichmentService.scopeSearchCriteria(requestInfo, criteria);
        criteria.setLimit(serviceRequestIds.size());
        criteria.setOffset(0);
        criteria.setIsPlainSearch(false);

        PgrSearchScope scope = searchAccessPolicyService.resolveScope(requestInfo, tenantId, config.getStateLevelTenantIdLength());
        List<ServiceWrapper> wrappers = pgrRepository.getServiceWrappers(criteria, scope);
        if (CollectionUtils.isEmpty(wrappers))
            return Collections.emptySet();
        wrappers = searchAccessPolicyService.enforce(requestInfo, tenantId, scope, wrappers);
        if (CollectionUtils.isEmpty(wrappers))
            return Collections.emptySet();
        return wrappers.stream().map(w -> w.getService().getServiceRequestId()).collect(Collectors.toSet());
    }

    /**
     * The employees the complaint is assigned to right now. Empty for a queue state and for a
     * terminal state: an assignee left on a RESOLVED or REJECTED complaint owns nothing any more.
     * Fails closed — an unreadable workflow refuses the action rather than skipping the check.
     */
    private List<String> currentAssignees(String serviceRequestId, String tenantId, RequestInfo requestInfo) {
        StringBuilder url = workflowService.getprocessInstanceSearchURL(tenantId, serviceRequestId);
        // Bounded like the escalation lookup: workflow pages history at 10 by default, and a
        // truncated history would drop the row that names the assignee.
        url.append("&history=true&limit=").append(EscalationService.PROCESS_HISTORY_LIMIT);
        Object result = serviceRequestRepository.fetchResult(url, RequestInfoWrapper.builder().requestInfo(requestInfo).build());
        if (result == null)
            throw new CustomException("PGR_AUTHORIZATION_WORKFLOW_UNAVAILABLE",
                    "Could not read the workflow of complaint " + serviceRequestId);
        ProcessInstanceResponse response = mapper.convertValue(result, ProcessInstanceResponse.class);
        List<ProcessInstance> history = response == null ? null : response.getProcessInstances();
        if (CollectionUtils.isEmpty(history))
            return Collections.emptyList();
        ProcessInstance latest = history.get(0);
        if (latest.getState() != null && Boolean.TRUE.equals(latest.getState().getIsTerminateState()))
            return Collections.emptyList();
        return EscalationService.assigneesInCurrentOccupancy(history);
    }

    private boolean isAboveInReportingChain(String callerUuid, List<String> assignees, RequestInfo requestInfo, String tenantId) {
        for (String assignee : assignees) {
            Set<String> seen = new HashSet<>(Collections.singleton(assignee));
            String current = assignee;
            for (int hop = 0; hop < MAX_REPORTING_CHAIN_HOPS; hop++) {
                String supervisor = hrmsUtil.getSupervisorUuid(current, requestInfo, tenantId);
                if (supervisor == null || supervisor.isBlank() || !seen.add(supervisor))
                    break;
                if (supervisor.equals(callerUuid))
                    return true;
                current = supervisor;
            }
        }
        return false;
    }

    private static boolean isInternal(User user) {
        if (USER_TYPE_SYSTEM.equalsIgnoreCase(user.getType()))
            return true;
        return user.getRoles() != null
                && user.getRoles().stream().anyMatch(r -> r != null && INTERNAL_MICROSERVICE_ROLE.equals(r.getCode()));
    }
}
