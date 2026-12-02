package org.egov.pgr.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.egov.common.contract.request.RequestInfo;
import org.egov.common.contract.request.Role;
import org.egov.common.contract.request.User;
import org.egov.pgr.config.PGRConfiguration;
import org.egov.pgr.policy.PgrSearchScope;
import org.egov.pgr.policy.SearchAccessPolicyService;
import org.egov.pgr.repository.PGRRepository;
import org.egov.pgr.repository.ServiceRequestRepository;
import org.egov.pgr.util.HRMSUtil;
import org.egov.pgr.util.Principals;
import org.egov.pgr.web.models.RequestSearchCriteria;
import org.egov.pgr.web.models.Service;
import org.egov.pgr.web.models.ServiceRequest;
import org.egov.pgr.web.models.ServiceWrapper;
import org.egov.pgr.web.models.Workflow;
import org.egov.tracer.model.CustomException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #2846 — who may act on a complaint through _update once pgr.complaint.authorization.enabled is on.
 * The workflow history is a JSON fixture in egov-workflow-v2's newest-first shape.
 */
class ComplaintAccessServiceTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final String TENANT = "pg.citya";
    private static final String COMPLAINT_ID = "PG-PGR-2026-12-02-000001";
    private static final String COMPLAINANT = "citizen-1";
    private static final String LME = "lme-1";
    private static final String SUPERVISOR = "supervisor-1";
    private static final String HEAD = "head-1";
    private static final String OTHER_LME = "lme-other-department";

    private static final String PENDING_AT_LME = "state-pendingatlme";
    private static final String PENDING_FOR_ASSIGNMENT = "state-pendingforassignment";
    private static final String RESOLVED = "state-resolved";

    private PGRConfiguration config;
    private SearchAccessPolicyService searchAccessPolicyService;
    private PGRRepository pgrRepository;
    private ServiceRequestRepository serviceRequestRepository;
    private HRMSUtil hrmsUtil;
    private ComplaintAccessService access;

    @BeforeEach
    void setUp() {
        config = mock(PGRConfiguration.class);
        when(config.getComplaintAuthorizationEnabled()).thenReturn(true);
        when(config.getStateLevelTenantIdLength()).thenReturn(1);
        when(config.getComplaintAuthorizationScopedRoles()).thenReturn(List.of("GRO"));
        when(config.getComplaintAuthorizationScopedActions()).thenReturn(List.of("REASSIGN"));
        searchAccessPolicyService = mock(SearchAccessPolicyService.class);
        when(searchAccessPolicyService.resolveScope(any(), anyString(), anyInt())).thenReturn(PgrSearchScope.UNRESTRICTED);
        when(searchAccessPolicyService.enforce(any(), anyString(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(3));
        pgrRepository = mock(PGRRepository.class);
        serviceRequestRepository = mock(ServiceRequestRepository.class);
        hrmsUtil = mock(HRMSUtil.class);
        WorkflowService workflowService = mock(WorkflowService.class);
        when(workflowService.getprocessInstanceSearchURL(anyString(), anyString()))
                .thenAnswer(inv -> new StringBuilder("http://wf/_search?tenantId=" + inv.getArgument(0)
                        + "&businessIds=" + inv.getArgument(1)));
        access = new ComplaintAccessService(config, mock(EnrichmentService.class), searchAccessPolicyService,
                pgrRepository, workflowService, serviceRequestRepository, hrmsUtil, new Principals(), M);
        reportsTo(LME, SUPERVISOR);
        reportsTo(SUPERVISOR, HEAD);
    }

    // ── fixtures ────────────────────────────────────────────────────────────

    private static RequestInfo caller(String type, String uuid, String... roles) {
        List<Role> roleList = Arrays.stream(roles).map(r -> Role.builder().code(r).tenantId(TENANT).build())
                .collect(Collectors.toList());
        RequestInfo requestInfo = new RequestInfo();
        requestInfo.setUserInfo(User.builder().type(type).uuid(uuid).roles(roleList).build());
        return requestInfo;
    }

    private static RequestInfo employee(String uuid) {
        return caller("EMPLOYEE", uuid, "EMPLOYEE", "PGR_LME");
    }

    private static Service complaint() {
        return Service.builder().serviceRequestId(COMPLAINT_ID).tenantId(TENANT).accountId(COMPLAINANT).build();
    }

    private static ServiceRequest update(RequestInfo requestInfo, String action) {
        return ServiceRequest.builder().requestInfo(requestInfo).service(complaint())
                .workflow(Workflow.builder().action(action).build()).build();
    }

    private static Map<String, Object> step(String action, String stateUuid, boolean terminal, String... assignees) {
        return Map.of(
                "businessId", COMPLAINT_ID,
                "action", action,
                "state", Map.of("uuid", stateUuid, "isTerminateState", terminal),
                "assignes", Arrays.stream(assignees).map(a -> Map.of("uuid", a)).collect(Collectors.toList()));
    }

    @SafeVarargs
    private void history(Map<String, Object>... newestFirst) {
        when(serviceRequestRepository.fetchResult(any(StringBuilder.class), any()))
                .thenReturn(Map.of("ProcessInstances", List.of(newestFirst)));
    }

    private void reportsTo(String employee, String supervisor) {
        when(hrmsUtil.getSupervisorUuid(eq(employee), any(), eq(TENANT))).thenReturn(supervisor);
    }

    private void inScope(boolean visible) {
        when(pgrRepository.getServiceWrappers(any(RequestSearchCriteria.class), any()))
                .thenReturn(visible ? List.of(ServiceWrapper.builder().service(complaint()).build()) : List.of());
    }

    private void assertRefused(ServiceRequest request) {
        CustomException ex = assertThrows(CustomException.class, () -> access.authorizeUpdate(request, complaint()));
        assertEquals(ComplaintAccessService.NOT_AUTHORIZED, ex.getCode());
    }

    private void assertAllowed(ServiceRequest request) {
        assertDoesNotThrow(() -> access.authorizeUpdate(request, complaint()));
    }

    // ── flag and internal callers ───────────────────────────────────────────

    @Test
    void flagOffChecksNothing() {
        when(config.getComplaintAuthorizationEnabled()).thenReturn(false);
        assertAllowed(update(caller("CITIZEN", "someone-else", "CITIZEN"), "RATE"));
        verify(serviceRequestRepository, never()).fetchResult(any(StringBuilder.class), any());
    }

    @Test
    void escalationSchedulerAsSystemUserIsNotChecked() {
        assertAllowed(update(caller("SYSTEM", "system-user", "SYSTEM"), "ESCALATE"));
        verify(serviceRequestRepository, never()).fetchResult(any(StringBuilder.class), any());
    }

    @Test
    void callerWithoutIdentityIsRefused() {
        assertRefused(update(new RequestInfo(), "RESOLVE"));
    }

    // ── citizens ────────────────────────────────────────────────────────────

    @Test
    void complainantMayActOnTheirOwnComplaint() {
        assertAllowed(update(caller("CITIZEN", COMPLAINANT, "CITIZEN"), "REOPEN"));
    }

    @Test
    void anotherCitizenIsRefused() {
        assertRefused(update(caller("CITIZEN", "someone-else", "CITIZEN"), "RATE"));
    }

    // ── assigned complaints and escalation ──────────────────────────────────

    @Test
    void currentAssigneeMayAct() {
        history(step("ASSIGN", PENDING_AT_LME, false, LME), step("APPLY", PENDING_FOR_ASSIGNMENT, false));
        assertAllowed(update(employee(LME), "RESOLVE"));
    }

    @Test
    void originalOfficerIsRefusedOnceTheComplaintIsEscalatedAwayFromThem() {
        history(step("ESCALATE", PENDING_AT_LME, false, SUPERVISOR),
                step("ASSIGN", PENDING_AT_LME, false, LME),
                step("APPLY", PENDING_FOR_ASSIGNMENT, false));
        assertRefused(update(employee(LME), "RESOLVE"));
    }

    @Test
    void supervisorItWasEscalatedToMayAct() {
        history(step("ESCALATE", PENDING_AT_LME, false, SUPERVISOR), step("ASSIGN", PENDING_AT_LME, false, LME));
        assertAllowed(update(employee(SUPERVISOR), "RESOLVE"));
    }

    @Test
    void anyoneHigherInTheReportingChainMayAct() {
        history(step("ASSIGN", PENDING_AT_LME, false, LME));
        assertAllowed(update(employee(HEAD), "REASSIGN"));
    }

    @Test
    void employeeOutsideTheChainIsRefusedEvenWhenInScope() {
        history(step("ASSIGN", PENDING_AT_LME, false, LME));
        inScope(true);
        assertRefused(update(employee(OTHER_LME), "RESOLVE"));
    }

    @Test
    void aReportingToCycleEndsTheWalkInsteadOfLooping() {
        reportsTo(HEAD, LME);
        history(step("ASSIGN", PENDING_AT_LME, false, LME));
        assertRefused(update(employee(OTHER_LME), "RESOLVE"));
        verify(hrmsUtil, times(1)).getSupervisorUuid(eq(LME), any(), eq(TENANT));
    }

    // ── scoped exception: a GRO reassigning a peer LME's complaint ───────────

    private static final String GRO_PEER = "gro-peer-of-lme";

    @Test
    void groMayReassignAComplaintHeldByAPeerLmeInsideTheirScope() {
        history(step("ASSIGN", PENDING_AT_LME, false, LME));
        inScope(true);
        assertAllowed(update(caller("EMPLOYEE", GRO_PEER, "EMPLOYEE", "GRO"), "REASSIGN"));
    }

    @Test
    void groMayNotResolveAComplaintHeldByAPeerLme() {
        history(step("ASSIGN", PENDING_AT_LME, false, LME));
        inScope(true);
        assertRefused(update(caller("EMPLOYEE", GRO_PEER, "EMPLOYEE", "GRO", "PGR_LME"), "RESOLVE"));
    }

    @Test
    void groReassignOutsideTheirScopeIsRefused() {
        history(step("ASSIGN", PENDING_AT_LME, false, LME));
        inScope(false);
        assertRefused(update(caller("EMPLOYEE", GRO_PEER, "EMPLOYEE", "GRO"), "REASSIGN"));
    }

    @Test
    void reassignByARoleNotInTheSettingIsRefused() {
        history(step("ASSIGN", PENDING_AT_LME, false, LME));
        inScope(true);
        assertRefused(update(employee(OTHER_LME), "REASSIGN"));
    }

    @Test
    void emptySettingTurnsTheScopedExceptionOff() {
        when(config.getComplaintAuthorizationScopedRoles()).thenReturn(List.of(""));
        history(step("ASSIGN", PENDING_AT_LME, false, LME));
        inScope(true);
        assertRefused(update(caller("EMPLOYEE", GRO_PEER, "EMPLOYEE", "GRO"), "REASSIGN"));
    }

    @Test
    void escalatedAwayOfficerWhoAlsoHoldsGroCanReturnItToTheQueueButNotResolveIt() {
        // Officers often hold GRO next to PGR_LME; the exception is per action for exactly this case.
        history(step("ESCALATE", PENDING_AT_LME, false, SUPERVISOR), step("ASSIGN", PENDING_AT_LME, false, LME));
        inScope(true);
        RequestInfo lmeAndGro = caller("EMPLOYEE", LME, "EMPLOYEE", "PGR_LME", "GRO");
        assertRefused(update(lmeAndGro, "RESOLVE"));
        assertAllowed(update(lmeAndGro, "REASSIGN"));
    }

    // ── unassigned complaints: department / jurisdiction scope ──────────────

    @Test
    void unassignedComplaintInsideScopeMayBeActedOn() {
        history(step("APPLY", PENDING_FOR_ASSIGNMENT, false));
        inScope(true);
        assertAllowed(update(caller("EMPLOYEE", "gro-1", "EMPLOYEE", "GRO"), "ASSIGN"));
    }

    @Test
    void unassignedComplaintOutsideScopeIsRefused() {
        history(step("APPLY", PENDING_FOR_ASSIGNMENT, false));
        inScope(false);
        assertRefused(update(caller("EMPLOYEE", "gro-other-area", "EMPLOYEE", "GRO"), "ASSIGN"));
    }

    @Test
    void terminalStateIgnoresALeftoverAssigneeAndFallsBackToScope() {
        history(step("RESOLVE", RESOLVED, true, LME), step("ASSIGN", PENDING_AT_LME, false, LME));
        inScope(true);
        assertAllowed(update(caller("EMPLOYEE", "csr-1", "EMPLOYEE", "CSR"), "REOPEN"));
    }

    @Test
    void unreadableWorkflowFailsClosed() {
        when(serviceRequestRepository.fetchResult(any(StringBuilder.class), any())).thenReturn(null);
        CustomException ex = assertThrows(CustomException.class,
                () -> access.authorizeUpdate(update(employee(LME), "RESOLVE"), complaint()));
        assertEquals("PGR_AUTHORIZATION_WORKFLOW_UNAVAILABLE", ex.getCode());
    }
}
