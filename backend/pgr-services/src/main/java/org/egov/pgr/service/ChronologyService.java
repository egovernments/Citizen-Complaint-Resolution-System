package org.egov.pgr.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.egov.common.contract.request.RequestInfo;
import org.egov.pgr.config.PGRConfiguration;
import org.egov.pgr.repository.PGRRepository;
import org.egov.pgr.repository.ServiceRequestRepository;
import org.egov.pgr.util.MDMSUtils;
import org.egov.pgr.web.models.ComplaintTemplateTypeConfig;
import org.egov.pgr.web.models.RequestInfoWrapper;
import org.egov.pgr.web.models.RequestSearchCriteria;
import org.egov.pgr.web.models.Service;
import org.egov.pgr.web.models.ServiceWrapper;
import org.egov.tracer.model.CustomException;
import org.springframework.util.CollectionUtils;

import java.util.HashMap;
import java.util.HashSet;
import java.util.regex.Pattern;
import org.springframework.web.util.UriComponentsBuilder;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static org.egov.pgr.util.PGRConstants.APPLY;
import static org.egov.pgr.util.PGRConstants.MASK_SENTINEL;
import static org.egov.pgr.util.PGRConstants.ROLE_CONFIDENTIAL_VIEWER;

/**
 * CRQ "Complaint Chronology Visibility" v2.0, AC-03: the chronology a CITIZEN
 * receives must not contain employee comments, attachments or identities — in
 * the API payload, not just on screen. The raw egov-workflow-v2
 * process/_search cannot make that call (it has no notion of who the
 * complainant is), so this endpoint wraps it: pgr-services fetches the
 * process instances server-side, applies the visibility rules for the
 * REQUESTER, and returns the response otherwise byte-shape-identical — the
 * frontend swaps one URL and nothing else.
 *
 * On this line the CITIZEN role no longer holds the raw workflow search action
 * (ACCESSCONTROL-ROLEACTIONS), so for a citizen this endpoint is the only path
 * to a complaint's history; employee screens keep using the raw search.
 *
 * Filtering happens on the raw JSON tree rather than via the ProcessInstance
 * model on purpose: a model round-trip silently drops any field the local
 * model does not know, which would change the payload shape for employees.
 *
 * Rules (mirroring the CRQ tables):
 *  - internal/system callers (a POSITIVE signal only — SYSTEM type or
 *    INTERNAL_MICROSERVICE_ROLE): untouched passthrough.
 *  - an ANONYMOUS caller (no server-vouched userInfo): an empty list. The
 *    gateway strips client-supplied userInfo from token-less requests but in
 *    audit mode still forwards them — absent identity must map to the LEAST
 *    privileged view, never to the internal passthrough.
 *  - the COMPLAINANT (and only on their own complaint): their own steps stay
 *    whole; the closing entry (RESOLVE / REJECT) keeps comment and
 *    attachments but loses the employee identity; every other employee step
 *    — the request for information (AWAITINGINFORMATION) included — is
 *    status-only (no comment, no documents, no assigner/assignes).
 *  - any other CITIZEN: an empty list — a citizen has no business reading
 *    another complaint's chronology, and this endpoint must not become an
 *    existence oracle for it.
 *  - EMPLOYEES: full content (they work the case history). On a CONFIDENTIAL
 *    complaint the complainant's identity inside assigner/assignes is masked
 *    unless the caller is authorized for THAT complaint's template
 *    (allowedViewerRoles, default CONFIDENTIAL_COMPLAINT_VIEWER) — the
 *    chronology twin of the service.citizen masking in PGRService (AC-06).
 *    The viewer role is the ONLY way staff see it: there is no exemption for
 *    the clerk who filed the complaint, nor for an employee session whose
 *    account happens to be the complainant's. The filing step (APPLY) is
 *    masked whole for uncleared staff, whoever performed it — a clerk who files
 *    at the counter often types their own contact as the complainant's, so the
 *    actor of that step identifies the complainant as surely as the card does.
 *    The viewer decision is per complaint, not global: one request may span
 *    templates with different viewer roles.
 */
@Slf4j
@org.springframework.stereotype.Service
public class ChronologyService {

    /**
     * Actions whose comment/attachments are addressed TO the citizen and so
     * survive the citizen filter (identity still never does): exactly the CRQ
     * closure exception (RESOLVE / REJECT), nothing else.
     *
     * AWAITINGINFORMATION is deliberately NOT here (product decision on
     * issue #94, 2026-09-10): the officer's request for information is an
     * internal step like any other, so the citizen sees THAT the complaint is
     * waiting on them but not the officer's text. The question reaches the
     * citizen out of band (the Reception Officer relays it; staff record the
     * answer via INFOFROMCITIZEN --COMMENT-->, a staff transition), so
     * stripping it does not deadlock the workflow.
     * RESOLVEBYSUPERVISOR is NOT here either: the citizen UI has never shown
     * its comment, so passing it would be a behaviour change, not parity —
     * revisit with product if the CRQ's closure rule should extend to it.
     */
    private static final Set<String> CITIZEN_CONTENT_ACTIONS = Set.of("RESOLVE", "REJECT");

    // Complaint ids and tenant codes as idgen / MDMS mint them. Anything else is rejected
    // up front: the values are forwarded to the workflow API as query parameters.
    private static final Pattern BUSINESS_ID = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final Pattern TENANT_ID = Pattern.compile("^[a-z0-9]+(\\.[a-z0-9]+)*$");

    private final ServiceRequestRepository repository;
    private final PGRRepository pgrRepository;
    private final PGRConfiguration config;
    private final MDMSUtils mdmsUtils;
    private final ObjectMapper mapper;
    private final ComplaintAccessService complaintAccessService;

    public ChronologyService(ServiceRequestRepository repository, PGRRepository pgrRepository,
                             PGRConfiguration config, MDMSUtils mdmsUtils, ObjectMapper mapper,
                             ComplaintAccessService complaintAccessService) {
        this.repository = repository;
        this.pgrRepository = pgrRepository;
        this.config = config;
        this.mdmsUtils = mdmsUtils;
        this.mapper = mapper;
        this.complaintAccessService = complaintAccessService;
    }

    public Object search(RequestInfo requestInfo, String tenantId, List<String> businessIds, Boolean history) {
        // No server-vouched identity → least privilege, and no workflow call at
        // all: the raw payload must not even transit on behalf of an anonymous
        // caller. Same empty shape the workflow returns for a no-match search.
        if (RequesterKind.of(requestInfo) == RequesterKind.ANONYMOUS)
            return emptyResponse();

        // Reject blanks up front rather than forwarding a malformed search.
        Set<String> idSet = businessIds == null ? Set.of()
                : businessIds.stream().filter(Objects::nonNull).map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .collect(Collectors.toCollection(LinkedHashSet::new));
        if (tenantId == null || tenantId.isBlank() || idSet.isEmpty())
            throw new CustomException("CHRONOLOGY_INVALID_REQUEST",
                    "tenantId and at least one businessId are required");
        if (!TENANT_ID.matcher(tenantId).matches() || idSet.stream().anyMatch(id -> !BUSINESS_ID.matcher(id).matches()))
            throw new CustomException("CHRONOLOGY_INVALID_REQUEST",
                    "tenantId or businessIds carry characters a complaint id never has");
        String joinedIds = String.join(",", idSet);

        // Built and encoded as proper query parameters — the raw values came from the
        // caller and must not be able to smuggle extra parameters into the workflow call.
        UriComponentsBuilder builder = UriComponentsBuilder
                .fromHttpUrl(config.getWfHost() + config.getWfProcessInstanceSearchPath())
                .queryParam("tenantId", tenantId)
                .queryParam("businessIds", joinedIds);
        if (Boolean.TRUE.equals(history))
            builder.queryParam("history", "true");
        StringBuilder url = new StringBuilder(builder.build().encode().toUriString());

        Object wfResult = repository.fetchResult(url,
                RequestInfoWrapper.builder().requestInfo(requestInfo).build());
        // fetchResult swallows transport failures (workflow down / timeout) and
        // returns null — surface that as an explicit error instead of an NPE
        // for citizens or a silent empty 200 for internal callers.
        if (wfResult == null)
            throw new CustomException("CHRONOLOGY_WORKFLOW_UNAVAILABLE",
                    "Workflow service did not return a chronology for: " + joinedIds);
        ObjectNode root = mapper.valueToTree(wfResult);

        if (RequesterKind.of(requestInfo) == RequesterKind.INTERNAL)
            return root;

        // The complaints these instances belong to — who the complainant is and
        // whether the complaint is confidential drive every rule below. The
        // Set-valued criteria field is the one that renders as an IN-clause
        // (the single-valued field is an equality and would match nothing on
        // a multi-id request).
        RequestSearchCriteria criteria = new RequestSearchCriteria();
        criteria.setTenantId(tenantId);
        criteria.setServiceRequestIds(idSet);
        List<ServiceWrapper> complaints = pgrRepository.getServiceWrappers(criteria);

        // Viewer authorization is resolved per template (caseRelatedTo), then
        // stamped onto each complaint's context: authorization for one
        // template must not unlock a different template's complaint.
        Map<String, Boolean> viewerByTemplate = new HashMap<>();
        Map<String, ComplaintContext> byBusinessId = new HashMap<>();
        for (ServiceWrapper w : complaints) {
            Service svc = w.getService();
            boolean confidential = svc.getExtendedAttributes() != null
                    && svc.getExtendedAttributes().getIsConfidentialSafe();
            String caseRelatedTo = svc.getExtendedAttributes() != null
                    ? svc.getExtendedAttributes().getCaseRelatedTo() : null;
            boolean viewer = confidential && viewerByTemplate.computeIfAbsent(
                    caseRelatedTo == null ? "" : caseRelatedTo,
                    t -> isConfidentialViewer(requestInfo, tenantId, caseRelatedTo));
            byBusinessId.put(svc.getServiceRequestId(),
                    new ComplaintContext(svc.getAccountId(), confidential, caseRelatedTo, viewer));
        }

        // With record-level authorization on, an employee reads only complaints inside their search
        // scope or assigned to them; the employee filter below drops instances with no context.
        if (complaintAccessService.isEnabled() && RequesterKind.of(requestInfo) == RequesterKind.EMPLOYEE) {
            Set<String> readable = new HashSet<>(complaintAccessService.visibleServiceRequestIds(requestInfo, tenantId, idSet));
            readable.addAll(assignedTo(root, requestInfo.getUserInfo().getUuid()));
            byBusinessId.keySet().retainAll(readable);
        }

        filterForRequester(root, requestInfo, byBusinessId);
        return root;
    }

    /**
     * Business ids whose returned instances route the complaint to {@code uuid}.
     *
     * <p>Deliberately wider than the {@code _update} rule, which accepts only the CURRENT assignee (or
     * someone above them): reading the history is allowed to anyone a returned instance routed the
     * complaint to, such as the officer it was escalated away from. Acting is not.
     */
    static Set<String> assignedTo(ObjectNode root, String uuid) {
        Set<String> ids = new HashSet<>();
        JsonNode instances = root.get("ProcessInstances");
        if (uuid == null || instances == null || !instances.isArray())
            return ids;
        for (JsonNode pi : instances) {
            JsonNode assignes = pi.get("assignes");
            if (assignes == null || !assignes.isArray())
                continue;
            for (JsonNode a : assignes)
                if (uuid.equals(a.path("uuid").asText(null)))
                    ids.add(pi.path("businessId").asText(null));
        }
        return ids;
    }

    private ObjectNode emptyResponse() {
        ObjectNode root = mapper.createObjectNode();
        root.putNull("ResponseInfo");
        root.putArray("ProcessInstances");
        root.put("totalCount", 0);
        return root;
    }

    /** Viewer check against ONE template's allowedViewerRoles (default role when MDMS lists none). */
    private boolean isConfidentialViewer(RequestInfo requestInfo, String tenantId, String caseRelatedTo) {
        if (requestInfo.getUserInfo() == null || requestInfo.getUserInfo().getRoles() == null)
            return false;
        List<String> viewerRoles = List.of(ROLE_CONFIDENTIAL_VIEWER);
        try {
            ComplaintTemplateTypeConfig cfg = mdmsUtils.fetchComplaintTemplateTypeConfig(
                    requestInfo, tenantId, caseRelatedTo);
            if (cfg != null && !CollectionUtils.isEmpty(cfg.getAllowedViewerRoles()))
                viewerRoles = cfg.getAllowedViewerRoles();
        } catch (Exception e) {
            log.warn("chronology: template config lookup failed, using the default viewer role", e);
        }
        final List<String> allowed = viewerRoles;
        return requestInfo.getUserInfo().getRoles().stream().anyMatch(r -> allowed.contains(r.getCode()));
    }

    // ------------------------------------------------------------------
    // Pure filtering core — package-visible for unit tests.
    // ------------------------------------------------------------------

    enum RequesterKind {
        INTERNAL, CITIZEN, EMPLOYEE, ANONYMOUS;

        static RequesterKind of(RequestInfo requestInfo) {
            // INTERNAL requires a POSITIVE signal. Absent userInfo is NOT one:
            // the gateway strips client-supplied userInfo from token-less
            // requests and, in audit mode, forwards them — classifying that as
            // internal would hand the raw payload to anonymous callers.
            if (requestInfo == null || requestInfo.getUserInfo() == null)
                return ANONYMOUS;
            if ("SYSTEM".equalsIgnoreCase(requestInfo.getUserInfo().getType()))
                return INTERNAL;
            if (requestInfo.getUserInfo().getRoles() != null
                    && requestInfo.getUserInfo().getRoles().stream()
                            .anyMatch(r -> "INTERNAL_MICROSERVICE_ROLE".equals(r.getCode())))
                return INTERNAL;
            if ("CITIZEN".equalsIgnoreCase(requestInfo.getUserInfo().getType()))
                return CITIZEN;
            return EMPLOYEE;
        }
    }

    static final class ComplaintContext {
        final String accountId;
        final boolean confidential;
        final String caseRelatedTo;
        /** Caller may see this complaint's confidential identity in clear — decided per template. */
        final boolean viewerAuthorized;

        ComplaintContext(String accountId, boolean confidential, String caseRelatedTo, boolean viewerAuthorized) {
            this.accountId = accountId;
            this.confidential = confidential;
            this.caseRelatedTo = caseRelatedTo;
            this.viewerAuthorized = viewerAuthorized;
        }
    }

    static void filterForRequester(ObjectNode root, RequestInfo requestInfo,
                                   Map<String, ComplaintContext> contexts) {
        JsonNode instancesNode = root.get("ProcessInstances");
        if (instancesNode == null || !instancesNode.isArray())
            return;
        ArrayNode instances = (ArrayNode) instancesNode;

        RequesterKind kind = RequesterKind.of(requestInfo);
        // Guarded again here (search() already returns early) so the filter is
        // safe no matter who calls it — internal callers are pure passthrough,
        // anonymous callers get nothing.
        if (kind == RequesterKind.INTERNAL)
            return;
        if (kind == RequesterKind.ANONYMOUS) {
            instances.removeAll();
            if (root.has("totalCount"))
                root.put("totalCount", 0);
            return;
        }
        String callerUuid = requestInfo.getUserInfo() != null ? requestInfo.getUserInfo().getUuid() : null;

        if (kind == RequesterKind.CITIZEN) {
            // A citizen may read only their own complaints' chronology.
            Set<String> ownBusinessIds = new HashSet<>();
            for (Map.Entry<String, ComplaintContext> e : contexts.entrySet())
                if (e.getValue().accountId != null && e.getValue().accountId.equals(callerUuid))
                    ownBusinessIds.add(e.getKey());
            for (int i = instances.size() - 1; i >= 0; i--) {
                ObjectNode pi = (ObjectNode) instances.get(i);
                String businessId = text(pi, "businessId");
                if (!ownBusinessIds.contains(businessId)) {
                    instances.remove(i);
                    continue;
                }
                filterInstanceForComplainant(pi, contexts.get(businessId).accountId);
            }
            // The count must describe what is left, or it becomes an existence oracle.
            if (root.has("totalCount"))
                root.put("totalCount", instances.size());
            return;
        }

        // EMPLOYEE: full content; on confidential complaints, mask the
        // complainant's identity in the actor blocks unless the caller is
        // authorized for THAT complaint's template. No owner exemption on a
        // staff session: the clerk who filed it is staff like any other.
        for (int i = instances.size() - 1; i >= 0; i--) {
            ObjectNode pi = (ObjectNode) instances.get(i);
            ComplaintContext ctx = contexts.get(text(pi, "businessId"));
            if (ctx == null) {
                // No PGR record behind this instance (not one of the requested complaints,
                // or not readable here) — never return it unfiltered.
                instances.remove(i);
                continue;
            }
            if (!ctx.confidential || ctx.viewerAuthorized)
                continue;
            // The filing step names whoever filed: the citizen, or the clerk who typed
            // the complainant's details — which at a counter are often the clerk's own.
            if (APPLY.equals(text(pi, "action")))
                maskPerson(pi.get("assigner"));
            else
                maskPersonIfComplainant(pi.get("assigner"), ctx.accountId);
            JsonNode assignes = pi.get("assignes");
            if (assignes != null && assignes.isArray())
                for (JsonNode a : assignes)
                    maskPersonIfComplainant(a, ctx.accountId);
        }
        if (root.has("totalCount"))
            root.put("totalCount", instances.size());
    }

    /**
     * CRQ §3 for the complainant's own view: own steps stay whole; the closing
     * entry keeps comment + documents but drops the employee identity; every
     * other employee step becomes status-only. nextActions / state / dates are
     * always preserved — the citizen sees THAT the complaint moved.
     */
    private static void filterInstanceForComplainant(ObjectNode pi, String accountId) {
        JsonNode assigner = pi.get("assigner");
        String actorUuid = assigner != null && assigner.isObject() ? text((ObjectNode) assigner, "uuid") : null;
        boolean ownStep = accountId != null && accountId.equals(actorUuid);
        if (ownStep) {
            // The citizen's own step (APPLY / REOPEN / RATE / their COMMENT):
            // comment, documents and the assigner (which IS the citizen) stay.
            // But assignes names the OFFICER the step was routed TO — an
            // employee identity that must not reach the citizen. A REOPEN, for
            // instance, carries the supervisor it lands on. Strip it.
            pi.putNull("assignes");
            return;
        }
        // Set.of collections reject null lookups — a migrated row may carry no
        // action at all, which is simply "not citizen-facing", not a 500.
        String action = text(pi, "action");
        boolean citizenContent = action != null && CITIZEN_CONTENT_ACTIONS.contains(action);
        if (!citizenContent) {
            pi.putNull("comment");
            pi.putNull("documents");
        }
        // Employee identity never reaches the citizen — closing entry included.
        pi.putNull("assigner");
        pi.putNull("assignes");
    }

    private static void maskPersonIfComplainant(JsonNode person, String accountId) {
        if (person == null || !person.isObject() || accountId == null)
            return;
        if (!accountId.equals(text((ObjectNode) person, "uuid")))
            return;
        maskPerson(person);
    }

    private static void maskPerson(JsonNode person) {
        if (person == null || !person.isObject())
            return;
        ObjectNode p = (ObjectNode) person;
        for (String field : new String[] { "name", "userName", "mobileNumber", "emailId", "correspondenceAddress" })
            if (p.hasNonNull(field))
                p.put(field, MASK_SENTINEL);
        // The account link is identity too (/user/_search resolves it) — same rule as
        // PGRService's complainant masking.
        p.putNull("uuid");
        p.putNull("id");
    }

    private static String text(ObjectNode node, String field) {
        JsonNode v = node.get(field);
        return v != null && v.isTextual() ? v.asText() : null;
    }
}
